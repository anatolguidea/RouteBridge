"""Record or void an entitlement for a manually issued RouteBridge invoice."""

import argparse
import base64
import datetime as dt
import os
import subprocess
import sys
import uuid


BEGIN = r"""
begin isolation level read committed;
select true as locked from pg_advisory_xact_lock(hashtextextended(:'tenant',0)) \gset
select convert_from(decode(:'invoice','base64'),'UTF8') invoice,
    convert_from(decode(:'operator','base64'),'UTF8') operator \gset
"""

ACTIVATE = r"""
select convert_from(decode(:'plan','base64'),'UTF8') plan \gset
with tenant as (
    select id from tenants where id=:'tenant'::uuid
), existing as (
    select plan_name,starts_on,expires_on,monthly_deliveries,active_vehicles
    from subscriptions where tenant_id=:'tenant'::uuid and invoice_reference=:'invoice' and voided_at is null
), inserted as (
    insert into subscriptions(tenant_id,id,plan_name,invoice_reference,starts_on,expires_on,monthly_deliveries,active_vehicles)
    select id,gen_random_uuid(),:'plan',:'invoice',:'starts_on'::date,:'expires_on'::date,
        :'monthly_deliveries'::int,:'vehicles'::int from tenant
    where not exists(select 1 from existing) and not exists(
        select 1 from subscriptions where tenant_id=:'tenant'::uuid and voided_at is null
          and starts_on<=:'expires_on'::date and expires_on>=:'starts_on'::date
    ) returning *
), audited as (
    insert into audit_log(tenant_id,id,action,target_id,details)
    select tenant_id,gen_random_uuid(),'SUBSCRIPTION_ACTIVATED',id,jsonb_build_object(
        'operator',:'operator','database_user',session_user,'invoice_reference',invoice_reference,'plan_name',plan_name,
        'starts_on',starts_on,'expires_on',expires_on,'monthly_deliveries',monthly_deliveries,'active_vehicles',active_vehicles)
    from inserted returning 1
)
select case
    when exists(select 1 from audited) then 'ACTIVATED'
    when not exists(select 1 from tenant) then 'UNKNOWN_TENANT'
    when exists(select 1 from existing where plan_name=:'plan' and starts_on=:'starts_on'::date
        and expires_on=:'expires_on'::date and monthly_deliveries=:'monthly_deliveries'::int
        and active_vehicles=:'vehicles'::int) then 'UNCHANGED'
    when exists(select 1 from existing) then 'INVOICE_CONFLICT'
    else 'PERIOD_OVERLAPS' end;
"""

VOID = r"""
select convert_from(decode(:'reason','base64'),'UTF8') reason \gset
with voided as (
    update subscriptions set voided_at=clock_timestamp()
    where tenant_id=:'tenant'::uuid and invoice_reference=:'invoice' and voided_at is null
    returning tenant_id,id,invoice_reference
), audited as (
    insert into audit_log(tenant_id,id,action,target_id,details)
    select tenant_id,gen_random_uuid(),'SUBSCRIPTION_VOIDED',id,jsonb_build_object(
        'operator',:'operator','database_user',session_user,'invoice_reference',invoice_reference,'reason',:'reason')
    from voided returning 1
)
select case when exists(select 1 from audited) then 'VOIDED' else 'NO_CURRENT_INVOICE' end;
"""


def text_value(maximum):
    def parse(value):
        value = value.strip()
        if not 1 <= len(value) <= maximum or any(not character.isprintable() for character in value):
            raise argparse.ArgumentTypeError(f"Enter 1 to {maximum} printable characters")
        return value
    return parse


def quota(value):
    limit = int(value)
    if not 1 <= limit <= 2_147_483_647:
        raise argparse.ArgumentTypeError("Enter a positive 32-bit integer")
    return limit


def date_value(value):
    try:
        day = dt.date.fromisoformat(value)
        if day.isoformat() == value and 2000 <= day.year <= 2100:
            return day
    except ValueError:
        pass
    raise argparse.ArgumentTypeError("Enter a date in YYYY-MM-DD format between years 2000 and 2100")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--psql", default="psql", help="PostgreSQL client executable")
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--tenant", type=uuid.UUID, required=True, help="Company tenant UUID")
    common.add_argument("--invoice", type=text_value(120), required=True, help="External invoice reference")
    common.add_argument("--operator", type=text_value(100), required=True, help="Identifiable operator for audit")
    commands = parser.add_subparsers(dest="action", required=True)
    activation = commands.add_parser("activate", parents=[common], help="Record a new paid period")
    activation.add_argument("--plan", type=text_value(100), required=True)
    activation.add_argument("--from", dest="starts_on", type=date_value, required=True)
    activation.add_argument("--through", dest="expires_on", type=date_value, required=True)
    activation.add_argument("--vehicles", type=quota, required=True)
    activation.add_argument("--monthly-deliveries", type=quota, required=True)
    voiding = commands.add_parser("void", parents=[common], help="Void an activation and retain its history")
    voiding.add_argument("--reason", type=text_value(250), required=True)
    args = parser.parse_args()
    bindings = {name: value for name, value in vars(args).items() if name not in {"psql", "action"}}
    if args.action == "activate" and args.expires_on < args.starts_on:
        parser.error("--through must be on or after --from")

    command = [args.psql, "-XqAtw", "-v", "ON_ERROR_STOP=1", "-f", "-"]
    # The Windows psql executable may transliterate characters in native command-line arguments.
    for name in bindings.keys() & {"invoice", "operator", "plan", "reason"}:
        bindings[name] = base64.b64encode(bindings[name].encode("utf-8")).decode("ascii")
    command.extend(f"--set={name}={value}" for name, value in bindings.items())
    query = BEGIN + (ACTIVATE if args.action == "activate" else VOID) + "\ncommit;\n"
    try:
        result = subprocess.run(command, input=query.encode("utf-8"), capture_output=True, timeout=30, check=True,
                                env={**os.environ, "PGCLIENTENCODING": "UTF8"})
    except (OSError, subprocess.SubprocessError):
        sys.exit("Subscription operation failed. Check PostgreSQL connectivity and the operator role's permissions.")
    outcome = result.stdout.decode("ascii").strip()
    if outcome not in {"ACTIVATED", "UNCHANGED", "VOIDED"}:
        sys.exit(outcome)
    print(outcome)


if __name__ == "__main__":
    main()

"""Issue a short-lived enrollment ticket using an operator's PostgreSQL access."""

import argparse
import hashlib
import secrets
import subprocess
import sys


ISSUE = """
with eligible as (
    select u.id from users u left join account_mfa f on f.user_id=u.id
    where u.email=:'email' and u.active and (not :'reset'::boolean or f.user_id is not null)
      and exists (
          select 1 from memberships m where m.user_id=u.id and m.active
            and (m.role in ('OWNER','ADMIN') or f.user_id is not null)
      )
), issued as (
    insert into account_mfa(user_id,factor_id,ticket_hash,ticket_expires_at)
    select id,gen_random_uuid(),:'ticket_hash',now()+(:'minutes'::integer * interval '1 minute')
    from eligible
    on conflict (user_id) do update set factor_id=excluded.factor_id,secret_cipher=null,last_step=null,
        ticket_hash=excluded.ticket_hash,ticket_expires_at=excluded.ticket_expires_at,failures=0,failures_expire_at=null
    where account_mfa.secret_cipher is null or :'reset'::boolean
    returning user_id
), audited as (
    insert into audit_log(tenant_id,id,action,target_id,details)
    select m.tenant_id,gen_random_uuid(),
           case when :'reset'::boolean then 'MFA_RESET_TICKET_ISSUED' else 'MFA_TICKET_ISSUED' end,
           m.user_id,jsonb_build_object('operator',:'operator','reason',:'reason')
    from issued i join memberships m on m.user_id=i.user_id and m.active
    returning id
)
select exists(select 1 from audited);
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("email", help="Account receiving the enrollment ticket")
    parser.add_argument("--operator", required=True, help="Identifiable operator for audit")
    parser.add_argument("--reason", required=True, help="Enrollment or recovery reference")
    parser.add_argument("--reset", action="store_true", help="Revoke the current factor and previous MFA sessions")
    parser.add_argument("--minutes", type=int, default=20)
    parser.add_argument("--psql", default="psql", help="PostgreSQL client executable")
    args = parser.parse_args()
    email, operator, reason = args.email.strip().lower(), args.operator.strip(), args.reason.strip()
    if not (email and 1 <= len(operator) <= 100 and 1 <= len(reason) <= 250 and 5 <= args.minutes <= 60):
        parser.error("Provide an account, operator, reason, and a validity between 5 and 60 minutes")

    ticket = secrets.token_urlsafe(32)
    digest = hashlib.sha256(ticket.encode("ascii")).hexdigest()
    bindings = {
        "email": email, "operator": operator, "reason": reason,
        "reset": str(args.reset).lower(), "minutes": str(args.minutes), "ticket_hash": digest,
    }
    command = [args.psql, "-XqAt", "-v", "ON_ERROR_STOP=1", "-f", "-"]
    command.extend(f"--set={name}={value}" for name, value in bindings.items())
    try:
        result = subprocess.run(command, input=ISSUE.encode("utf-8"), capture_output=True, timeout=20, check=True)
    except (OSError, subprocess.SubprocessError):
        sys.exit("Ticket was not issued. Check the connection and the operator's database access.")
    if result.stdout.strip() != b"t":
        sys.exit("No eligible account. For an enrolled account, verify identity before using --reset.")
    print(ticket)


if __name__ == "__main__":
    main()

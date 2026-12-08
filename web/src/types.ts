import type {ShipmentCommercial} from './ShipmentDetails'
export type Role = 'OWNER'|'ADMIN'|'DISPATCHER'|'DRIVER'|'FINANCE'
export type Profile = {tenant_id:string;user:{id:string;name:string;email:string};role:Role;timezone:string;demo:boolean;
  memberships:{id:string;name:string;role:Role;language:'ro'|'ru'}[]}
export type Delivery = {id:string;version:number;external_id:string;delivery_key:string;delivery_date:string;
  source_primary_id?:string|null;bulk_class?:string;stage?:string;custody?:string;
  eligibility_state:string;execution_state:string;contact_name:string|null;phone:string|null;weight_grams:number|null;
  volume_cm3:number|null;cod_minor:number|null;currency:string|null;window_start:string;window_end:string;issues:string[];
  required:boolean;raw_text:string;address_state:string;lat:number|null;lon:number|null;source:string;allocated:boolean}
export type Depot = {id:string;name:string;address:string;lat:number;lon:number;active:boolean;version:number;loading_seconds:number}
export type Vehicle = {id:string;name:string;plate:string;capacity_grams:number;capacity_cm3:number|null;active:boolean;version:number;routing_profile?:string}
export type Driver = {id:string;name:string;active:boolean;access_active:boolean;version:number}
export type Shift = {id:string;round_label?:string|null;vehicle_id:string;driver_id:string;driver_name:string;vehicle_name:string;plate:string;
  start_time:string;end_time:string;break_start:string|null;break_seconds:number;active:boolean;driver_access:boolean;version:number}
export type Fleet = {depots:Depot[];vehicles:Vehicle[];drivers:Driver[];shifts:Shift[];routing_profiles?:string[]}
export type GeoLine = {type:'LineString';coordinates:[number,number][]}
export type EvidencePolicy='optional'|'signed_receipt'|'receipt_and_document'
export type Stop = {id:string;delivery_id:string;position:number;eta:string;service_end:string;raw_text:string;lat:number;lon:number;
  window_rule_snapshot?:'service_start'|'service_end'|null;window_start_at?:string|null;window_end_at?:string|null;service_started_at?:string|null;
  reconciled_event_id?:string|null;commercial?:ShipmentCommercial|null;stage?:string;custody?:string;departed_at?:string|null;
  activity_type?:'delivery'|'pickup'|'dropoff';pickup_stop_id?:string|null;
  evidence_policy?:EvidencePolicy;documentation_status?:'pending'|'complete'|'exception'|null;documentation_exception?:string|null;
  contact_name:string|null;phone:string|null;instructions:string|null;cod_minor:number|null;currency:string|null;
  execution_state:string;eligibility_state:string;active?:boolean;exception?:string|null;route_issue:string|null;
  cargo_status?:'ONBOARD'|'DELIVERED'|'RETURNED'|'UNVERIFIED_RELEASE';planned_grams?:number|null;returned_at?:string|null;
  attempt_id:string|null;attempt_outcome:string|null;attempt_reason:string|null}
export type Cargo = {onboard_stops:number;known_weight_grams:number;unknown_weight_stops:number;unverified_release_stops?:number}
export type Route = {id:string;version:number;state:string;vehicle_name:string;driver_name:string;driver_access:boolean;plate:string;stops:Stop[];
  plan_id:string;plan_revision?:number;round_label?:string|null;round_start?:string;round_end?:string;route_date:string;timezone?:string;
  published_at:string;downloaded_at:string|null;accepted_at:string|null;loaded_at:string|null;completed_at:string|null;
  cargo?:Cargo|null;
  replaces_route_version?:number|null;
  measurement?:{version:number;distance_meters:number;duration_seconds:number;cost_minor:number|null;source:string;reference:string};
  geometry:GeoLine;estimate:{distance_meters:number;duration_seconds:number;cost_scaled:number;cost_scale:number;demo:boolean}}
export type RouteProposal = {vehicle:string;start:number;end:number;distance_meters:number;duration_seconds:number;cost_scaled:number;
  geometry:GeoLine;stops:{id:string;eta:number;service_end:number}[]}
export type PaymentMethod='CASH'|'CARD'|'TRANSFER'
export type CollectedPayment={amount:number;method:PaymentMethod}
export type RouteReplacement={route_id:string;route_version:number}
export type ActivePlanningTime={id:string;started_at:string}
export type ShiftLabel=Pick<Shift,'vehicle_name'|'driver_name'|'round_label'>&Partial<Pick<Shift,'start_time'|'end_time'>>
export type PlanningInputs = {
  inputs_token:string;
  depots:Pick<Depot,'id'|'name'|'lat'|'lon'>[];
  stops:(Pick<Delivery,'id'|'external_id'|'raw_text'|'required'>&{lat:number;lon:number})[];
  shifts:(ShiftLabel&{id:string})[];
  stop_count:number;shift_count:number;max_stops:number;max_shifts:number;
  planning_time?:ActivePlanningTime|null;
  allow_optional_omissions?:boolean;
  replacement?:RouteReplacement&{changes:{id:string;external_id:string;raw_text:string;state:'blocked'|'cancelled'|'excluded'|'moved'}[]}
}
export type PlanStopLabel={external_id:string;raw_text?:string;window_rule?:'service_start'|'service_end'}
export type Plan = {id:string;draft_revision:number;state:string;error_code:string|null;published_at:string|null;
  planning_time_session_id?:string|null;
  phase?:'PREPARING'|'MATRIX'|'SOLVER'|'VALIDATION'|null;phase_started_at?:string|null;
  snapshot:{depot:Pick<Depot,'id'|'lat'|'lon'|'loading_seconds'>;
    vehicles:{id:string;vehicle_id:string;driver_id:string;capacity_grams:number;capacity_cm3:number|null;
      start:number;end:number;break_start:number;break_seconds:number;loading_seconds:number}[];
    stops:{id:string;lat:number;lon:number;version:number;grams:number;volume_cm3:number|null;
      earliest:number;latest:number;service_seconds:number;required:boolean;activity_type?:'pickup'|'dropoff'}[];
    review?:{depot_name:string;stops:Record<string,PlanStopLabel>;shifts:Record<string,ShiftLabel>};
    replacement?:RouteReplacement;
    selection?:{date:string;depot_id:string;filter:'READY_UNALLOCATED'|'ROUTE_REVISION';cutoff_at:string};
    horizon_start_utc:string;timezone?:string};
  result:null|{status:string;routes:RouteProposal[];unassigned:{id:string;reason:string}[];solver_ms:number;matrix_ms:number;matrix_version:string;
    solver_version?:string;omission_penalty_scaled?:number;schedule_savings_scaled?:number};
  changes?:{new_deliveries:string[];backlog_hash:string;changed_deliveries:string[];fleet_changed:boolean;settings_changed?:boolean;route_changed?:boolean;
    routing_changed?:boolean}}
export type Job = {id:string;state:string;kind:string;error_code:string|null;created_at:string;total?:string|null;payload_purged_at?:string|null;
  attempts?:number;outbox_state?:'PENDING'|'SENT'|'SUPERSEDED'|'CANCELLED'|null;
  result?:{total:number;scope:string;results:Record<string,number>;classification:Record<string,number>;projection_truncated?:boolean;
    items:{row?:number;source_record_id:string;result:string;classification:string;code?:string}[]}}
export type Accepted = {job_id:string;status_url:string}
export type Overview = {deliveries:{total:number;ready:number;blocked:number;delivered:number;failed:number};
  routes:{routes:number;accepted:number;downloaded:number;distance_meters:number};sync:{pending:number}}
export type Connection = {id:string;provider:string;name:string;domain:string|null;status:string;last_success_at:string|null;mapping_version:number|null;
  callback_ready?:boolean|null;adapter_profile?:string;entity_type_id?:number|null;qualification?:string;source_instance_key?:string|null;source_origin?:string|null}


alter table shifts add column round_label text check (char_length(round_label) between 1 and 80);

drop index shift_driver_day;
drop index shift_vehicle_day;
create index shift_driver_intervals on shifts(tenant_id,shift_date,driver_id,start_time,end_time) where active;
create index shift_vehicle_intervals on shifts(tenant_id,shift_date,vehicle_id,start_time,end_time) where active;

drop index route_driver_day;
drop index route_vehicle_day;
create unique index route_active_round on route_versions(tenant_id,shift_id) where state<>'withdrawn';
create index route_active_vehicle_day on route_versions(tenant_id,vehicle_id,route_date) where state<>'withdrawn';
create index route_active_driver_day on route_versions(tenant_id,driver_id,route_date) where state<>'withdrawn';

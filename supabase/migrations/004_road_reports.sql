-- Drivers' road reports (two taps in the app). Live reports are kept 48 hours. Speed cameras are kept
-- permanently in speed_cameras; jam reports also build jam_hotspots (about 100 m cells per hour and
-- kind of day), which the app uses as a small penalty when ranking routes.
create table if not exists road_reports (
    id bigserial primary key,
    created_at timestamptz not null default now(),
    driver_hash text not null,
    kind text not null check (kind in ('JAM', 'ACCIDENT', 'FLOOD', 'POLICE', 'SPEEDCAM', 'HAZARD')),
    lat double precision not null check (lat between 0.5 and 7.6),
    lon double precision not null check (lon between 99.0 and 105.0),
    heading_deg smallint check (heading_deg between 0 and 360),
    speed_kmh smallint,
    aggregated boolean not null default false
);
create index if not exists road_reports_recent on road_reports (created_at);
create index if not exists road_reports_pos on road_reports (lat, lon);
alter table road_reports enable row level security;
do $$ begin
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_road_reports') then
        create policy anon_insert_road_reports on road_reports for insert to anon with check (aggregated = false);
    end if;
end $$;
revoke all on road_reports from anon;
grant insert on road_reports to anon;
grant usage on sequence road_reports_id_seq to anon;

create table if not exists speed_cameras (
    id bigserial primary key,
    lat double precision not null, lon double precision not null, heading_deg smallint,
    reports integer not null default 1, drivers integer not null default 1,
    first_seen timestamptz not null default now(), last_seen timestamptz not null default now()
);
create table if not exists jam_hotspots (
    cell_lat numeric(7, 3) not null, cell_lon numeric(7, 3) not null,
    day_type text not null check (day_type in ('workday', 'weekend')),
    hour smallint not null check (hour between 0 and 23),
    reports integer not null default 0, drivers integer not null default 0,
    last_seen timestamptz not null default now(),
    primary key (cell_lat, cell_lon, day_type, hour)
);
alter table speed_cameras enable row level security;
alter table jam_hotspots enable row level security;
revoke all on speed_cameras, jam_hotspots from anon;

-- Live reports in a box, clustered to ~50 m per kind, plus every known speed camera.
create or replace function reports_in_box(s double precision, w double precision, n double precision, e double precision)
returns table(kind text, lat double precision, lon double precision, age_min double precision, reports integer)
language sql stable security definer set search_path = public as $$
    select kind, avg(lat), avg(lon), extract(epoch from now() - max(created_at)) / 60, count(distinct driver_hash)::int
    from road_reports
    where created_at > now() - interval '48 hours' and kind <> 'SPEEDCAM'
      and lat between s and n and lon between w and e
    group by kind, round(lat::numeric * 2000), round(lon::numeric * 2000)
    union all
    select 'SPEEDCAM', lat, lon, extract(epoch from now() - last_seen) / 60, drivers
    from speed_cameras where lat between s and n and lon between w and e
    union all
    -- a new speed camera shows straight away, before the nightly job files it
    select 'SPEEDCAM', avg(lat), avg(lon), extract(epoch from now() - max(created_at)) / 60, count(distinct driver_hash)::int
    from road_reports where kind = 'SPEEDCAM' and not aggregated and lat between s and n and lon between w and e
    group by round(lat::numeric * 2000), round(lon::numeric * 2000)
    limit 3000;
$$;
grant execute on function reports_in_box(double precision, double precision, double precision, double precision) to anon;

create or replace function hotspots_in_box(s double precision, w double precision, n double precision, e double precision, p_day_type text, p_hour integer)
returns table(lat double precision, lon double precision, reports integer, drivers integer)
language sql stable security definer set search_path = public as $$
    select cell_lat::double precision, cell_lon::double precision, reports, drivers from jam_hotspots
    where day_type = p_day_type and hour = p_hour and cell_lat between s and n and cell_lon between w and e
      and last_seen > now() - interval '120 days'
    limit 3000;
$$;
grant execute on function hotspots_in_box(double precision, double precision, double precision, double precision, text, integer) to anon;

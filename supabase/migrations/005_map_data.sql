-- Fixed map data loaded monthly from OpenStreetMap by .github/workflows/map-data.yml (training/mapdata.py).
alter table speed_cameras add column if not exists source text not null default 'driver';
alter table speed_cameras add column if not exists osm_id bigint;
create unique index if not exists speed_cameras_osm on speed_cameras (osm_id) where osm_id is not null;

create table if not exists toll_plazas (
    osm_id bigint primary key,
    lat double precision not null, lon double precision not null,
    name text, operator text,
    updated_at timestamptz not null default now()
);
alter table toll_plazas enable row level security;
revoke all on toll_plazas from anon;

create or replace function tolls_in_box(s double precision, w double precision, n double precision, e double precision)
returns table(lat double precision, lon double precision, name text)
language sql stable security definer set search_path = public as $$
    select lat, lon, coalesce(name, '') from toll_plazas where lat between s and n and lon between w and e limit 2000;
$$;
grant execute on function tolls_in_box(double precision, double precision, double precision, double precision) to anon;

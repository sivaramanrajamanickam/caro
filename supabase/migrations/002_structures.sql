-- Flyovers / underpasses confirmed by drivers after a trip (CARO asks only where the map has no bridge tags
-- and the road shapes suggest one). One row per answer; the app reads the per-spot majority.
create table if not exists structure_reports (
    id bigserial primary key,
    created_at timestamptz not null default now(),
    driver_hash text not null,
    lat double precision not null check (lat between 0.5 and 7.6),
    lon double precision not null check (lon between 99.0 and 105.0),
    approach_deg smallint not null check (approach_deg between 0 and 360),
    side text not null check (side in ('left', 'right', 'straight')),
    level smallint not null check (level in (-1, 0, 1, 9)),   -- 1 flyover, 0 road below/beside, -1 underpass, 9 no structure
    road_name text check (length(road_name) <= 120)
);
create index if not exists structure_reports_pos on structure_reports (lat, lon);

alter table structure_reports enable row level security;
do $$ begin
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_structures') then
        create policy anon_insert_structures on structure_reports for insert to anon with check (true);
    end if;
end $$;
revoke all on structure_reports from anon;
grant insert on structure_reports to anon;
grant usage on sequence structure_reports_id_seq to anon;

-- Majority answer per spot (~11 m grid, 30-degree approach, branch side), one vote per driver (latest answer).
create or replace function structures_in_box(s double precision, w double precision, n double precision, e double precision)
returns table(lat double precision, lon double precision, approach_deg double precision, side text, level smallint, votes integer)
language sql stable security definer set search_path = public as $$
    with latest as (
        select distinct on (driver_hash, round(lat::numeric, 4), round(lon::numeric, 4), (approach_deg / 30), side)
               lat, lon, approach_deg, side, level, driver_hash
        from structure_reports
        where lat between s and n and lon between w and e
        order by driver_hash, round(lat::numeric, 4), round(lon::numeric, 4), (approach_deg / 30), side, created_at desc
    ), counted as (
        select round(lat::numeric, 4) as glat, round(lon::numeric, 4) as glon, (approach_deg / 30) as abin, side, level,
               avg(lat) as lat, avg(lon) as lon, avg(approach_deg)::double precision as approach_deg, count(*)::int as votes
        from latest group by 1, 2, 3, 4, 5
    )
    select distinct on (glat, glon, abin, side) lat, lon, approach_deg, side, level, votes
    from counted order by glat, glon, abin, side, votes desc
    limit 5000;
$$;
grant execute on function structures_in_box(double precision, double precision, double precision, double precision) to anon;

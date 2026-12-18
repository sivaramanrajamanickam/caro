-- Crash reports from the app (no locations). The nightly crash job decodes them into GitHub issues.
create table if not exists crash_reports (
    id bigserial primary key,
    received_at timestamptz not null default now(),
    app_version text, build integer, git_sha text, happened_at text,
    device text, android text, api integer,
    ram_total_mb bigint, ram_free_mb bigint, low_memory boolean, heap_used_mb bigint, heap_max_mb bigint,
    thread text, exception text, message text, stack text check (length(stack) <= 20000),
    network text, screen text, state text, breadcrumbs text check (length(breadcrumbs) <= 20000),
    decoded_stack text, signature text, issue_number integer, triaged_at timestamptz
);
alter table crash_reports enable row level security;
do $$ begin
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_crashes') then
        create policy anon_insert_crashes on crash_reports for insert to anon with check (triaged_at is null and issue_number is null);
    end if;
end $$;
revoke all on crash_reports from anon;
grant insert on crash_reports to anon;
grant usage on sequence crash_reports_id_seq to anon;

-- Every spot where the app GUESSED a flyover from road shapes (whether or not anyone answered).
-- The nightly job checks each one against OpenStreetMap (any bridge/tunnel/layer within 50 m) and
-- records the result as a weighted vote, so false alarms stop for everyone.
create table if not exists structure_flags (
    id bigserial primary key,
    created_at timestamptz not null default now(),
    driver_hash text not null,
    lat double precision not null check (lat between 0.5 and 7.6),
    lon double precision not null check (lon between 99.0 and 105.0),
    approach_deg smallint not null check (approach_deg between 0 and 360),
    side text not null check (side in ('left', 'right', 'straight')),
    guess text not null check (guess in ('UP', 'STAY_LOW', 'UNDER', 'STAY_TOP')),
    road_name text check (length(road_name) <= 120),
    checked_at timestamptz, check_result text
);
create index if not exists structure_flags_unchecked on structure_flags (checked_at) where checked_at is null;
alter table structure_flags enable row level security;
do $$ begin
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_flags') then
        create policy anon_insert_flags on structure_flags for insert to anon with check (checked_at is null);
    end if;
end $$;
revoke all on structure_flags from anon;
grant insert on structure_flags to anon;
grant usage on sequence structure_flags_id_seq to anon;

-- Votes now carry a weight: a driver's answer counts 1, the automatic map check 0.6, so one driver who
-- actually drove it beats the map check, and two map checks never outvote two drivers.
alter table structure_reports add column if not exists weight real not null default 1;
alter table structure_reports add column if not exists source text not null default 'driver';
do $$ begin
    if exists (select 1 from pg_policies where policyname = 'anon_insert_structures') then
        drop policy anon_insert_structures on structure_reports;
    end if;
    create policy anon_insert_structures on structure_reports for insert to anon with check (weight = 1 and source = 'driver');
end $$;

create or replace function structures_in_box(s double precision, w double precision, n double precision, e double precision)
returns table(lat double precision, lon double precision, approach_deg double precision, side text, level smallint, votes integer)
language sql stable security definer set search_path = public as $$
    with latest as (
        select distinct on (driver_hash, round(lat::numeric, 4), round(lon::numeric, 4), (approach_deg / 30), side)
               lat, lon, approach_deg, side, level, weight
        from structure_reports
        where lat between s and n and lon between w and e
        order by driver_hash, round(lat::numeric, 4), round(lon::numeric, 4), (approach_deg / 30), side, created_at desc
    ), counted as (
        select round(lat::numeric, 4) as glat, round(lon::numeric, 4) as glon, (approach_deg / 30) as abin, side, level,
               avg(lat) as lat, avg(lon) as lon, avg(approach_deg)::double precision as approach_deg, sum(weight) as score
        from latest group by 1, 2, 3, 4, 5
    )
    select distinct on (glat, glon, abin, side) lat, lon, approach_deg, side, level, greatest(1, round(score * 10))::int as votes
    from counted order by glat, glon, abin, side, score desc
    limit 5000;
$$;
grant execute on function structures_in_box(double precision, double precision, double precision, double precision) to anon;

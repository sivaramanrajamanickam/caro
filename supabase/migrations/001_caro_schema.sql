-- CARO shared traffic intelligence. Idempotent: safe to run again (the GitHub "setup" job does).
-- Layers: phones do L1-L3 (raw GPS never leaves the phone); segment_observations is the inbox;
-- the nightly job does L4 (cross-driver corroboration) and L5 (consensus) into segment_weights.

create extension if not exists postgis;

-- ---------- road segments (directional; id = "<fromOsmNode>-<toOsmNode>") ----------
create table if not exists road_segments (
    segment_id   text primary key,
    road_name    text,
    length_m     real,
    base_s       real,                       -- routing-profile estimate (cold start)
    geom         geometry(LineString, 4326), -- optional; filled when known
    first_seen   timestamptz default now(),
    last_seen    timestamptz default now()
);
create index if not exists road_segments_geom on road_segments using gist (geom);

-- ---------- inbox: one row per segment traversal (partitioned by month) ----------
create table if not exists segment_observations (
    id             bigint generated always as identity,
    driver_hash    text not null check (char_length(driver_hash) = 32),
    journey_hash   text not null,
    segment_id     text not null check (char_length(segment_id) between 3 and 64),
    entry_at       timestamptz not null,
    day_key        smallint not null check (day_key between 1 and 8),
    bucket         smallint not null check (bucket between 0 and 95),
    condition      text not null check (condition in ('NORMAL','WET','EXCEPTIONAL')),
    observed_s     real not null check (observed_s between 1 and 7200),
    normalised_s   real not null check (normalised_s between 1 and 7200),
    stopped_s      real not null default 0,
    base_s         real not null check (base_s >= 0),
    length_m       real not null check (length_m between 1 and 5000),
    quality        real not null check (quality between 0 and 1),
    plausibility   text not null,
    z              real,
    road_name      text,
    model_version  text,
    received_at    timestamptz not null default now(),
    consumed       boolean not null default false,
    primary key (id, entry_at)
) partition by range (entry_at);

create table if not exists segment_observations_default partition of segment_observations default;
create index if not exists obs_segment_time on segment_observations (segment_id, entry_at);
create index if not exists obs_unconsumed on segment_observations (consumed, received_at) where not consumed;
create index if not exists obs_dupe on segment_observations (journey_hash, segment_id);

-- Monthly partitions are created ahead by the nightly job via this function.
create or replace function caro_ensure_partition(month_start date) returns void language plpgsql as $$
declare
    name text := 'segment_observations_' || to_char(month_start, 'YYYY_MM');
begin
    if to_regclass(name) is null then
        execute format('create table %I partition of segment_observations for values from (%L) to (%L)',
                       name, month_start, (month_start + interval '1 month')::date);
    end if;
end $$;

-- ---------- consensus (Layer 5): one row per segment x day x 15-min slot x condition ----------
create table if not exists segment_weights (
    segment_id    text not null,
    day_key       smallint not null,
    bucket        smallint not null,
    condition     text not null,             -- NORMAL, WET, EXCEPTIONAL, MODEL (LightGBM prior)
    weight        double precision not null,
    mean_log      double precision not null,
    m2_log        double precision not null,
    journeys      integer not null,
    drivers       integer not null,
    outliers      integer not null default 0,
    updated_at    timestamptz not null default now(),
    model_version text not null,
    primary key (segment_id, day_key, bucket, condition)
);

-- Versioned history: corrections never erase what was believed before (for investigations).
create table if not exists segment_weights_history (
    snapshot_at   timestamptz not null default now(),
    like segment_weights
);
create index if not exists weights_history_seg on segment_weights_history (segment_id, snapshot_at);

-- Per-driver distinct segment count, so a new driver on a segment raises the independent-driver count once.
create table if not exists segment_drivers (
    segment_id  text not null,
    day_key     smallint not null,
    bucket      smallint not null,
    condition   text not null,
    driver_hash text not null,
    primary key (segment_id, day_key, bucket, condition, driver_hash)
);

-- ---------- models, training and evaluation ----------
create table if not exists model_versions (
    version       text primary key,
    kind          text not null,             -- consensus | lightgbm
    created_at    timestamptz not null default now(),
    train_rows    integer,
    valid_rows    integer,
    mae_s         double precision,
    baseline_mae_s double precision,
    deployed      boolean not null default false,
    notes         text
);

create table if not exists model_training_history (
    id          bigint generated always as identity primary key,
    run_at      timestamptz not null default now(),
    observations_in integer,
    accepted    integer,
    quarantined integer,
    segments_updated integer,
    deleted_old integer,
    notes       text
);

create table if not exists prediction_evaluations (
    id          bigint generated always as identity primary key,
    run_at      timestamptz not null default now(),
    model_version text,
    n           integer,
    mae_s       double precision,
    median_ae_s double precision,
    mape_pct    double precision,
    drift_flag  boolean default false
);

-- Optional incident reports (expire after 24 h unless renewed). Not used by the v0.1 app yet.
create table if not exists incident_reports (
    id          bigint generated always as identity primary key,
    driver_hash text not null check (char_length(driver_hash) = 32),
    category    text not null check (category in ('accident','closure','flood','hazard','roadworks','breakdown')),
    segment_id  text,
    position    geography(Point, 4326),
    reported_at timestamptz not null default now(),
    expires_at  timestamptz not null default now() + interval '24 hours',
    confidence  real not null default 0.3,
    confirmations integer not null default 1
);

-- ---------- live traffic: last 30 minutes, other drivers only, aggregated ----------
create or replace function live_segments(segment_ids text[], exclude_driver text default '')
returns table(segment_id text, ratio double precision, drivers integer, age_min double precision, span_min double precision)
language sql stable security definer set search_path = public as $$
    with recent as (
        select o.segment_id, o.driver_hash, o.entry_at, o.normalised_s / greatest(coalesce(w.typical_s, o.base_s), 1) as r
        from segment_observations o
        left join lateral (
            select exp(sum(weight * mean_log) / nullif(sum(weight), 0)) as typical_s
            from segment_weights sw where sw.segment_id = o.segment_id and sw.condition = 'NORMAL'
        ) w on true
        where o.segment_id = any(segment_ids)
          and o.entry_at > now() - interval '30 minutes'
          and o.driver_hash <> exclude_driver
          and o.plausibility <> 'EXTREME'
    ), per_driver as (
        select segment_id, driver_hash, percentile_cont(0.5) within group (order by r) as r, max(entry_at) as last_at, min(entry_at) as first_at
        from recent group by segment_id, driver_hash
    )
    select segment_id,
           percentile_cont(0.5) within group (order by r) as ratio,
           count(*)::int as drivers,
           extract(epoch from now() - max(last_at)) / 60 as age_min,
           extract(epoch from max(last_at) - min(first_at)) / 60 as span_min
    from per_driver group by segment_id;
$$;

-- ---------- row-level security: the app's public (anon) key can only do this ----------
alter table segment_observations enable row level security;
alter table segment_weights enable row level security;
alter table road_segments enable row level security;
alter table incident_reports enable row level security;
alter table segment_weights_history enable row level security;
alter table segment_drivers enable row level security;
alter table model_versions enable row level security;
alter table model_training_history enable row level security;
alter table prediction_evaluations enable row level security;

do $$ begin
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_observations') then
        create policy anon_insert_observations on segment_observations for insert to anon
            with check (entry_at > now() - interval '14 days' and entry_at < now() + interval '10 minutes' and not consumed);
    end if;
    if not exists (select 1 from pg_policies where policyname = 'anon_read_weights') then
        create policy anon_read_weights on segment_weights for select to anon using (true);
    end if;
    if not exists (select 1 from pg_policies where policyname = 'anon_read_segments') then
        create policy anon_read_segments on road_segments for select to anon using (true);
    end if;
    if not exists (select 1 from pg_policies where policyname = 'anon_insert_incidents') then
        create policy anon_insert_incidents on incident_reports for insert to anon with check (expires_at <= now() + interval '25 hours');
    end if;
end $$;

-- anon may call the live function (it returns aggregates only, never individual rows).
grant execute on function live_segments(text[], text) to anon;
revoke all on segment_observations from anon;
grant insert on segment_observations to anon;
grant select on segment_weights, road_segments to anon;
grant insert on incident_reports to anon;

-- Very short road pieces (a few metres at speed) take under a second and can be under 1 m long.
-- The old checks (>= 1 s, >= 1 m) made the whole upload batch fail, so no summaries arrived.
do $$
begin
    if not exists (select 1 from pg_constraint where conname = 'obs_observed_s_ok') then
        alter table segment_observations drop constraint if exists segment_observations_observed_s_check;
        alter table segment_observations drop constraint if exists segment_observations_normalised_s_check;
        alter table segment_observations drop constraint if exists segment_observations_length_m_check;
        alter table segment_observations add constraint obs_observed_s_ok check (observed_s > 0 and observed_s <= 7200);
        alter table segment_observations add constraint obs_normalised_s_ok check (normalised_s > 0 and normalised_s <= 7200);
        alter table segment_observations add constraint obs_length_m_ok check (length_m > 0 and length_m <= 5000);
    end if;
end $$;

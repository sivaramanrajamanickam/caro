-- Phones measure flyovers themselves: the air-pressure sensor (barometer) sees the 5-8 m climb up a flyover.
-- Those automatic readings come in as weaker votes than a driver's own answer (barometer 0.8, GPS height 0.3).
do $$
begin
    if exists (select 1 from pg_policies where policyname = 'anon_insert_structures') then
        drop policy anon_insert_structures on structure_reports;
    end if;
    create policy anon_insert_structures on structure_reports for insert to anon with check (
        (weight = 1 and source = 'driver') or (weight = 0.8 and source = 'barometer') or (weight = 0.3 and source = 'gps-height'));
end $$;

-- "Delete this trip from learning" in the app: removes that trip's road summaries that the nightly job hasn't
-- merged yet. A phone can only name its own trips (random driver id hashed on the phone + trip id hash).
create or replace function forget_journey(p_driver text, p_journey text) returns integer
language plpgsql security definer set search_path = public as $$
declare n integer;
begin
    if p_driver is null or char_length(p_driver) <> 32 or p_journey is null or p_journey = '' then
        return 0;
    end if;
    delete from segment_observations where driver_hash = p_driver and journey_hash = p_journey and not consumed;
    get diagnostics n = row_count;
    return n;
end $$;
revoke all on function forget_journey(text, text) from public;
grant execute on function forget_journey(text, text) to anon;

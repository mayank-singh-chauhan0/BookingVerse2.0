-- ---------------------------------------------------------------------------
-- Hold several seats for one booking: ALL of them or NONE.
--
--   KEYS    = one key per seat: seat:hold:{<showId>}:<seatId>
--   ARGV[1] = bookingId (the new owner)
--   ARGV[2] = hold time in seconds (the key deletes itself afterwards)
--   returns 1 = all seats held, 0 = at least one was taken, nothing changed
--
-- Why Lua? Redis runs a script ATOMICALLY: no other command from any client
-- runs in between. Two users can't both see "seat free" and both take it.
-- Doing "check, then set" as separate commands from Java would have exactly
-- that race.
--
-- Why two loops? Check everything first, write only if all are free. If we
-- set keys while checking, a conflict on the 3rd seat would leave seats 1-2
-- half-held.
--
-- A key already owned by THIS booking counts as free (Stage 3). The request
-- arrives as a Kafka event, which can be delivered twice; e.g. we crash after
-- setting the keys but before our database transaction commits. The retry
-- must then succeed, not fail on its own keys.
-- ---------------------------------------------------------------------------
for i, key in ipairs(KEYS) do
  local owner = redis.call('GET', key)
  if owner and owner ~= ARGV[1] then
    return 0
  end
end
for i, key in ipairs(KEYS) do
  redis.call('SET', key, ARGV[1], 'EX', ARGV[2])
end
return 1

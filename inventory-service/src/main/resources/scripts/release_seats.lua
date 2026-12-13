-- ---------------------------------------------------------------------------
-- Release seat holds, but ONLY those still owned by the given booking.
--
--   KEYS    = seat keys
--   ARGV[1] = bookingId that wants to release
--   returns how many keys were deleted
--
-- Why check the owner? Picture this: booking A's hold expires, booking B
-- holds the same seat, THEN a slow "release" message for A arrives. A blind
-- DEL would free B's seat. Comparing the value first (atomically, inside the
-- script) makes a late or duplicate release harmless.
-- ---------------------------------------------------------------------------
local released = 0
for i, key in ipairs(KEYS) do
  if redis.call('GET', key) == ARGV[1] then
    redis.call('DEL', key)
    released = released + 1
  end
end
return released

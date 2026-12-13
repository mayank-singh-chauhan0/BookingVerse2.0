-- ---------------------------------------------------------------------------
-- The seats are now BOOKED (sold) in the database: make their Redis keys
-- permanent, so Redis keeps turning away requests for them cheaply.
-- Without this, the hold's 7-minute TTL would expire and every later request
-- for a sold seat would get past Redis and cost a database round trip.
--
-- KEYS: the seat keys   ARGV[1]: bookingId
--
-- SET without EX replaces the value AND removes the TTL. A key owned by
-- another booking is left alone (the database is the truth; that hold will
-- simply expire). A missing key (our hold's TTL already ran out) is recreated.
-- ---------------------------------------------------------------------------
local marked = 0
for i, key in ipairs(KEYS) do
    local owner = redis.call('GET', key)
    if (not owner) or owner == ARGV[1] then
        redis.call('SET', key, ARGV[1])
        marked = marked + 1
    end
end
return marked

-- ---------------------------------------------------------------------------
-- Admit the next users of one show's queue, at a fixed rate.
--
--   KEYS[1] queue      sorted set: user id -> place in line
--   KEYS[2] admitted   sorted set: user id -> admitted at (ms)
--   KEYS[3] last-admit string: when this script last admitted anyone (ms)
--   ARGV[1] rate per second
--   ARGV[2] admission TTL (ms): older admissions are forgotten
--   ARGV[3] max catch-up (ms)
--   ARGV[4] when these keys may expire (epoch ms): the sale's end + margin
--   returns how many users were admitted
--
-- Why it is safe to run this on EVERY waiting-room instance, every second,
-- with no lock: it reads and advances "last-admit" atomically (a Lua script
-- runs alone), and it uses REDIS's clock, not the callers' clocks. If two
-- instances call it 5 ms apart, the second one sees 5 ms elapsed, which is
-- worth 0 users, and does nothing. The admission rate stays exact no matter
-- how many instances run, crash or pause.
-- ---------------------------------------------------------------------------
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local rate = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local max_catch_up = tonumber(ARGV[3])
local expire_at = ARGV[4]

-- Admissions older than the TTL are over: the token has expired too
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now - ttl)

-- How much time has passed since the last batch, and how many users is that worth?
local last = tonumber(redis.call('GET', KEYS[3]))
if not last then
    last = now - 1000                     -- first run: one second's worth
end
local elapsed = math.min(now - last, max_catch_up)
local count = math.floor(elapsed * rate / 1000)
if count < 1 then
    return 0                              -- too soon: leave last-admit alone so time accumulates
end
redis.call('SET', KEYS[3], now, 'PXAT', expire_at)

-- The first `count` users in line (lowest scores) move to "admitted"
local popped = redis.call('ZPOPMIN', KEYS[1], count)
for i = 1, #popped, 2 do                  -- reply is [member1, score1, member2, score2, ...]
    redis.call('ZADD', KEYS[2], now, popped[i])
end
if #popped > 0 then
    redis.call('PEXPIREAT', KEYS[2], expire_at)
end
return #popped / 2

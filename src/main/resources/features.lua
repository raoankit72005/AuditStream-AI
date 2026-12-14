redis.replicate_commands()
-- Atomic per-vendor updates. Replays return the original feature snapshot.
local cached = redis.call('GET', KEYS[3])
if cached then return cached end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - 60000)
redis.call('ZADD', KEYS[1], now, ARGV[1])
redis.call('EXPIRE', KEYS[1], 65)
local velocity = redis.call('ZCARD', KEYS[1])
local count = tonumber(redis.call('HGET', KEYS[2], 'count') or 0)
local mean = tonumber(redis.call('HGET', KEYS[2], 'mean') or 0)
local amount = tonumber(ARGV[2])
local ratio = count == 0 and 1 or amount / mean
redis.call('HSET', KEYS[2], 'count', count+1, 'mean', mean + (amount-mean)/(count+1))
redis.call('EXPIRE', KEYS[2], 2592000)
local snapshot = velocity .. ',' .. ratio .. ',' .. count
redis.call('SET', KEYS[3], snapshot, 'EX', 86400)
return snapshot

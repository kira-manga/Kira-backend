-- One existing authority: UUID -> pending deadline or PINNED. No legacy integer/zset migration.
-- acquire: 0 admitted, 1/2/3 rate/quota, 4 capacity; activate: 0 expired/absent, 1 pinned;
-- release: 0 absent, 1 removed. Only an acknowledged activation may authorize provider work.
-- -1 means indeterminate/invalid coordination. Known argument/schema errors precede every write.
local MAX_INTEGER = 9007199254740991
local MAX_LEASES = 4096
local MAX_CLOCK_SKEW_MS = 60000
local PINNED = 'PINNED'

local function integer(value, minimum, maximum)
  local number = tonumber(value)
  if not number or number < minimum or number > maximum or number ~= math.floor(number) then return nil end
  return number
end

local function decimal(value, maximum)
  if type(value) ~= 'string' or #value > 16 then return nil end
  if value ~= '0' and not string.match(value, '^[1-9]%d*$') then return nil end
  return integer(value, 0, maximum)
end

local function token_valid(token)
  if type(token) ~= 'string' or #token ~= 36 then return false end
  local compact = string.gsub(token, '%-', '')
  return #compact == 32 and string.match(compact, '^[0-9a-f]+$') and
    string.sub(token, 9, 9) == '-' and string.sub(token, 14, 14) == '-' and
    string.sub(token, 19, 19) == '-' and string.sub(token, 24, 24) == '-' and
    string.sub(token, 15, 15) == '4' and string.match(string.sub(token, 20, 20), '^[89ab]$')
end

local acquiring = ARGV[1] == 'acquire'
local activating = ARGV[1] == 'activate'
if not acquiring and not activating and ARGV[1] ~= 'release' then return -1 end
if #KEYS ~= (acquiring and 4 or 1) or #ARGV ~= (acquiring and 7 or 3) then return -1 end
local token = ARGV[2]
local capacity = decimal(ARGV[acquiring and 6 or 3], MAX_LEASES)
if not token_valid(token) or not capacity or capacity < 1 then return -1 end

local key = KEYS[acquiring and 4 or 1]
local kind = redis.call('TYPE', key).ok
if kind ~= 'none' and kind ~= 'hash' then return -1 end
local maximum = 0
local peer_maximum = 0
local pins = 0
local owned = nil
local members = {}
if kind == 'hash' then
  local hlen = redis.call('HLEN', key)
  if hlen > ((acquiring or activating) and capacity or MAX_LEASES) then return -1 end
  members = redis.call('HGETALL', key)
  for i = 1, #members, 2 do
    local value = members[i + 1]
    if not token_valid(members[i]) then return -1 end
    if value == PINNED then
      pins = pins + 1
    else
      local expiry = decimal(value, MAX_INTEGER)
      if not expiry or expiry < 1 then return -1 end
      maximum = math.max(maximum, expiry)
      if members[i] ~= token then peer_maximum = math.max(peer_maximum, expiry) end
    end
    -- NX alone must not let an existing (even expired) token be reused as a new permit.
    if members[i] == token then
      if acquiring then return -1 end
      owned = value
    end
  end
  local retained_until = redis.call('PEXPIRETIME', key)
  if pins > 0 then
    if retained_until ~= -1 then return -1 end
  else
    if not integer(retained_until, 1, MAX_INTEGER) or retained_until < maximum then return -1 end
  end
end

if not acquiring and not activating then
  if not owned then return 0 end
  if redis.call('HDEL', key, token) ~= 1 then return -1 end
  if owned == PINNED then pins = pins - 1 end
  -- HDEL removes an empty hash. A remaining pin always keeps the key persistent.
  if pins == 0 and peer_maximum > 0 then
    if redis.call('PEXPIREAT', key, string.format('%.0f', peer_maximum)) ~= 1 then return -1 end
  end
  return 1
end

local time = redis.call('TIME')
local seconds = decimal(time[1], math.floor(MAX_INTEGER / 1000))
local micros = decimal(time[2], 999999)
if not seconds or not micros then return -1 end
local now = seconds * 1000 + math.floor(micros / 1000)
if now > MAX_INTEGER then return -1 end

if activating then
  if not owned then return 0 end
  if owned == PINNED then return -1 end
  if tonumber(owned) <= now then return 0 end
  -- Pinning never recreates an absent token. A partial/unknown write grants no authorization.
  if pins == 0 and redis.call('PERSIST', key) ~= 1 then return -1 end
  if redis.call('HSET', key, token, PINNED) ~= 0 then return -1 end
  return 1
end

local lease = decimal(ARGV[7], MAX_INTEGER)
if not lease or lease < 1 or lease > MAX_INTEGER - now then return -1 end
local deadline = now + lease
if now > MAX_INTEGER - MAX_CLOCK_SKEW_MS then return -1 end
local max_allowed = now + MAX_CLOCK_SKEW_MS

local windows = {60000, 60000, 86400000}
local limits = {}
local counts = {}
local cutoffs = {}
local rate_now = now
for i = 1, 3 do
  limits[i] = decimal(ARGV[i + 2], 2147483647)
  if not limits[i] then return -1 end
  for j = i + 1, 4 do
    if KEYS[i] == KEYS[j] then return -1 end
  end
  if limits[i] > 0 then
    local rate_kind = redis.call('TYPE', KEYS[i]).ok
    -- The existing names remain the authority. Legacy fixed counters are never reset/imported.
    if rate_kind ~= 'none' and rate_kind ~= 'zset' then return -1 end
    if rate_kind == 'zset' then
      -- Script-owned history: bounded extrema/collision reads, not a walk of every rate member.
      local first = redis.call('ZRANGE', KEYS[i], 0, 0, 'WITHSCORES')
      local last = redis.call('ZREVRANGE', KEYS[i], 0, 0, 'WITHSCORES')
      if #first ~= 2 or #last ~= 2 then return -1 end
      local first_score = integer(first[2], 0, max_allowed)
      local last_score = integer(last[2], 0, max_allowed)
      if not first_score or not last_score then return -1 end
      if last_score > MAX_INTEGER - windows[i] - 1 then return -1 end
      local retained_until = redis.call('PEXPIRETIME', KEYS[i])
      if retained_until ~= last_score + windows[i] + 1 then return -1 end
      -- Replayed/colliding UUIDs must not overwrite an event or obtain another permit.
      if redis.call('ZSCORE', KEYS[i], token) then return -1 end
      -- Tolerate a bounded backward wall-clock step (NTP/failover) without failing closed for up to 24h.
      if last_score > rate_now then rate_now = last_score end
    end
  end
end

-- Decide against one consistent server-time snapshot before any rate, quota, TTL or reservation mutation.
for i = 1, 3 do
  if limits[i] > 0 then
    -- Match memory's strict-before cutoff: an event exactly one window old still counts.
    -- The extra millisecond retains that boundary event until it can no longer count.
    if rate_now > MAX_INTEGER - windows[i] - 1 then return -1 end
    cutoffs[i] = string.format('%.0f', rate_now - windows[i])
    counts[i] = redis.call('ZCOUNT', KEYS[i], cutoffs[i], '+inf')
  end
end
for i = 1, 3 do
  if limits[i] > 0 and counts[i] >= limits[i] then return i end
end
local count = #members / 2
for i = 1, #members, 2 do
  if members[i + 1] ~= PINNED and tonumber(members[i + 1]) <= now then
    count = count - 1
  end
end
if count >= capacity then return 4 end

-- Commit only a fully admitted attempt. All enabled ledgers share its cross-instance UUID.
-- Disabled dimensions are neither read nor written. Denials never extend any event's lifetime.
for i = 1, 3 do
  if limits[i] > 0 then
    redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', '(' .. cutoffs[i])
    if redis.call('ZADD', KEYS[i], 'NX', string.format('%.0f', rate_now), token) ~= 1 then return -1 end
    if redis.call('PEXPIREAT', KEYS[i], string.format('%.0f', rate_now + windows[i] + 1)) ~= 1 then return -1 end
  end
end
for i = 1, #members, 2 do
  if members[i + 1] ~= PINNED and tonumber(members[i + 1]) <= now then
    redis.call('HDEL', key, members[i])
  end
end
if redis.call('HSETNX', key, token, string.format('%.0f', deadline)) ~= 1 then return -1 end
-- A pending reservation never lends a peer's execution pin an expiry.
if pins == 0 then
  if redis.call('PEXPIREAT', key, string.format('%.0f', math.max(maximum, deadline))) ~= 1 then return -1 end
end
return 0

-- Never include a newer, possibly uncommitted slot. Sequence numbers are strings.
local members = redis.call('ZREVRANGEBYLEX', KEYS[1], '[' .. ARGV[1], '-', 'LIMIT', 0, 256)
local live = 0
local victims = {}
for _, member in ipairs(members) do
    local slot = ARGV[2] .. string.gsub(member, '^0+', '')
    local raw = redis.call('GET', slot)
    if not raw then
        redis.call('ZREM', KEYS[1], member)
    else
        live = live + 1
        if live > tonumber(ARGV[4]) then
            victims[#victims+1] = {slot, member, cjson.decode(raw).messageId}
        end
    end
end
if live > tonumber(ARGV[3]) then
    for _, victim in ipairs(victims) do
        local raw = redis.call('GET', victim[1])
        if raw and cjson.decode(raw).messageId == victim[3] and redis.call("ZSCORE", KEYS[1], victim[2]) then
            redis.call('DEL', victim[1])
            redis.call('ZREM', KEYS[1], victim[2])
        end
    end
end
return live

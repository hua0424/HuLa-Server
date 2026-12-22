-- Standalone Redis. One bounded batch of rooms, newest first in each room.
local rows = {}
for i, key in ipairs(KEYS) do
    local room = string.sub(key, #('aichat:v2:recent:') + 1)
    local members = redis.call('ZREVRANGEBYLEX', key, '[' .. ARGV[2*i-1], '(' .. ARGV[2*i])
    for _, member in ipairs(members) do
        local seq = string.gsub(member, '^0+', '')
        local value = redis.call('GET', 'aichat:v2:msg:' .. room .. ':' .. seq)
        if value then
            rows[#rows+1] = room
            rows[#rows+1] = seq
            rows[#rows+1] = value
        end
    end
end
return rows

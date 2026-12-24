-- Standalone Redis. One bounded batch of rooms, newest first in each room.
-- ARGV layout per room i: [3*i-2]=upper, [3*i-1]=after, [3*i]=limit (0 = unlimited).
local rows = {}
for i, key in ipairs(KEYS) do
    local room = string.sub(key, #('aichat:v2:recent:') + 1)
    local upper = ARGV[3*i-2]
    local after = ARGV[3*i-1]
    local limit = tonumber(ARGV[3*i]) or 0
    local members = redis.call('ZREVRANGEBYLEX', key, '[' .. upper, '(' .. after)
    local count = 0
    for _, member in ipairs(members) do
        local seq = string.gsub(member, '^0+', '')
        local value = redis.call('GET', 'aichat:v2:msg:' .. room .. ':' .. seq)
        if value then
            rows[#rows+1] = room
            rows[#rows+1] = seq
            rows[#rows+1] = value
            count = count + 1
            if limit > 0 and count >= limit then
                break
            end
        end
    end
end
return rows

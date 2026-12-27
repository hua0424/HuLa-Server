-- Standalone Redis. One bounded batch of rooms, newest first in each room.
-- ARGV[1] = actorId (excluded from visibleUnreadCount).
-- ARGV layout per room i (1-based): [4*i-2]=upper, [4*i-1]=after, [4*i]=readSeq, [4*i+1]=limit (default 10).
local function gt(a, b)
    return #a > #b or (#a == #b and a > b)
end

local actor = ARGV[1] or ''
local rows = {}
for i, key in ipairs(KEYS) do
    local room = string.sub(key, #('aichat:v2:recent:') + 1)
    local upper = ARGV[4*i-2]
    local after = ARGV[4*i-1]
    local readSeq = ARGV[4*i] or '0'
    local limit = tonumber(ARGV[4*i+1]) or 10
    if limit > 0 then
        local members = redis.call('ZREVRANGEBYLEX', key, '[' .. upper, '(' .. after)
        local count = 0
        local unread = 0
        local previewSeq = nil
        local previewValue = nil
        for _, member in ipairs(members) do
            local seq = string.gsub(member, '^0+', '')
            if seq == '' then seq = '0' end
            if previewValue ~= nil and not gt(seq, readSeq) then
                break
            end
            local value = redis.call('GET', 'aichat:v2:msg:' .. room .. ':' .. seq)
            if value then
                local ok, item = pcall(cjson.decode, value)
                if ok and type(item) == 'table'
                    and item.roomId == room
                    and type(item.seq) == 'string' and item.seq == seq
                    and item.messageId ~= nil and item.messageId ~= cjson.null then
                    count = count + 1
                    if previewValue == nil then
                        previewSeq = seq
                        previewValue = value
                    end
                    if gt(seq, readSeq) and item.senderId ~= actor then
                        unread = unread + 1
                    end
                    if count >= limit then
                        break
                    end
                end
            end
        end
        if previewValue ~= nil then
            rows[#rows+1] = room
            rows[#rows+1] = previewSeq
            rows[#rows+1] = previewValue
            rows[#rows+1] = tostring(unread)
        end
    end
end
return rows

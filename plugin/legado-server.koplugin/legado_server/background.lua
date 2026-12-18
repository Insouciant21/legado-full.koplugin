local ffi_util = require("ffi/util")
local UIManager = require("ui/uimanager")
local json = require("rapidjson")

local Background = {}

-- Trapper's invisible widget dismisses a subprocess on a tap. Background
-- transfers need to survive normal input and return only a small status.
function Background.run(task, finished)
    local pid, fd = ffi_util.runInSubProcess(function(child_pid, output)
        local result = task()
        local status = { ok = result.ok }
        if not result.ok then
            status.code = tostring(result.code or "unknown"):sub(1, 64)
            status.message = tostring(result.message or ""):sub(1, 384)
            if type(result.status) == "number" then
                status.status = result.status
            end
            if type(result.server_url) == "string" and result.server_url ~= "" then
                status.server_url = result.server_url:sub(1, 256)
            end
            if result.rediscovery_tried == true then
                status.rediscovery_tried = true
            end
        end
        ffi_util.writeToFD(output, json.encode(status), true)
    end, true)
    if not pid then
        finished({ ok = false, code = "worker_start_failed", message = tostring(fd or "") })
        return nil
    end

    local finished_called = false
    local delay = 0.25
    local poll
    local function done(result)
        if finished_called then return end
        finished_called = true
        finished(result)
    end
    local function collect_and_clean()
        if ffi_util.isSubProcessDone(pid) then
            if fd then
                ffi_util.readAllFromFD(fd)
                fd = nil
            end
            return
        end
        if fd and ffi_util.getNonBlockingReadSize(fd) ~= 0 then
            ffi_util.readAllFromFD(fd)
            fd = nil
        end
        UIManager:scheduleIn(2, collect_and_clean)
    end
    poll = function()
        if finished_called then return end
        if not ffi_util.isSubProcessDone(pid) then
            delay = math.min(delay * 2, 1)
            UIManager:scheduleIn(delay, poll)
            return
        end
        -- The bounded result fits in the pipe. Read only after the child exits.
        local raw = fd and ffi_util.readAllFromFD(fd) or ""
        fd = nil
        local decoded, result = pcall(json.decode, raw)
        if not decoded or type(result) ~= "table" or type(result.ok) ~= "boolean" then
            result = { ok = false, code = "worker_result_missing" }
        end
        done(result)
    end
    UIManager:scheduleIn(delay, poll)
    return {
        pid = pid,
        cancel = function()
            if finished_called then return false end
            UIManager:unschedule(poll)
            ffi_util.terminateSubProcess(pid)
            UIManager:scheduleIn(0.5, collect_and_clean)
            done({ ok = false, cancelled = true, code = "cancelled", message = "cancelled by user" })
            return true
        end,
    }
end

return Background

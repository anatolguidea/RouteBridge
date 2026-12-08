-- Qualification profile for a single example vehicle. Copy beside OSRM car.lua.
local car = require('car')
local Sequence = require('lib/sequence')

local function setup()
  local profile = car.setup()
  profile.vehicle_height = 3.7
  profile.vehicle_width = 2.55
  profile.vehicle_length = 10.0
  profile.vehicle_weight = 12000
  profile.vehicle_max_speed = 85
  profile.access_tags_hierarchy = Sequence {'hgv', 'motor_vehicle', 'vehicle', 'access'}
  profile.restrictions = Sequence {'hgv', 'motor_vehicle', 'vehicle'}
  profile.access_tag_whitelist.hgv = true
  return profile
end

return {
  setup = setup,
  process_node = car.process_node,
  process_way = car.process_way,
  process_turn = car.process_turn
}

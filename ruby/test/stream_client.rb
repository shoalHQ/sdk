# The Ruby side of testserver/drive.py: prints "ready", then "got <type> <n>" per event.
require_relative "../lib/shoal"
$stdout.sync = true
shoal = Shoal::Client.new(base_url: ENV["SHOAL_TEST_STREAM_URL"])
ready = false
shoal.stream(agent_id: "a1", on_connect: -> { puts "ready" unless ready; ready = true }) do |e|
  puts "got #{e['type']} #{e['data']['n']}"
end

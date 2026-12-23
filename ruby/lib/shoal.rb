# Shoal: give each of your AI agents its own computer.
#
#   shoal = Shoal::Client.new          # reads SHOAL_API_KEY
#   pc = shoal.computer("agent-0042", blueprint: "bookkeeper")
#
# Standard library only.
require "json"
require "net/http"
require "uri"
require "openssl"
require_relative "shoal/version"
require_relative "shoal/errors"
require_relative "shoal/transport"
require_relative "shoal/computer"
require_relative "shoal/agent"
require_relative "shoal/callbacks"
require_relative "shoal/websocket"
require_relative "shoal/stream"
require_relative "shoal/client"

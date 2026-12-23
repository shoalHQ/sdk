require_relative "lib/shoal/version"

Gem::Specification.new do |s|
  s.name        = "useshoal"
  s.version     = Shoal::VERSION
  s.summary     = "Give each of your AI agents its own computer: the Ruby SDK for Shoal."
  s.authors     = ["KloudLite Labs"]
  s.license     = "MIT"
  s.homepage    = "https://useshoal.com"
  s.metadata    = {
    "documentation_uri" => "https://dev.useshoal.com/docs",
    "source_code_uri" => "https://github.com/shoalHQ/sdk/tree/main/ruby",
    "bug_tracker_uri" => "https://github.com/shoalHQ/sdk/issues"
  }
  s.files       = Dir["lib/**/*.rb"] + ["README.md"]
  s.required_ruby_version = ">= 3.0"
end

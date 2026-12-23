module Shoal
  # An error from the Shoal API, or from talking to it.
  class Error < StandardError
    attr_reader :status, :code, :body

    def initialize(message, status: nil, code: nil, body: nil)
      super(message)
      @status = status
      @code = code
      @body = body
    end
  end

  # The API key is missing, wrong or revoked (401).
  class AuthenticationError < Error; end
  # Something in the request isn't valid (400).
  class InvalidRequestError < Error; end
  # No such computer, blueprint, secret or run (404).
  class NotFoundError < Error; end
  # Not possible in the computer's current state (409).
  class ConflictError < Error; end
  # Refused, for example a run while the agent is off (422).
  class RefusedError < Error; end
  # Not available right now; safe to try again later (503).
  class NotAvailableError < Error; end
  # Shoal couldn't be reached.
  class ConnectionError < Error; end
  # A callback's signature didn't match, or it was too old.
  class SignatureError < Error; end

  # Run#wait: the run failed or was cancelled.
  class RunFailedError < Error
    attr_reader :run

    def initialize(run)
      super("Run #{run.id} #{run.state}: #{run.error || "no reason given"}", code: run.state)
      @run = run
    end
  end

  # Run#wait: the run didn't finish within the time given.
  class RunTimeoutError < Error
    attr_reader :run

    def initialize(run)
      super("Run #{run.id} is still #{run.state}", code: "timeout")
      @run = run
    end
  end

  BY_STATUS = {
    400 => InvalidRequestError, 401 => AuthenticationError, 404 => NotFoundError,
    409 => ConflictError, 422 => RefusedError, 503 => NotAvailableError
  }.freeze

  def self.error_for(status, body)
    err = body.is_a?(Hash) ? body["error"] : nil
    message = (err.is_a?(Hash) && err["message"]) || "Shoal answered #{status}"
    (BY_STATUS[status] || Error).new(message, status: status, code: err.is_a?(Hash) ? err["code"] : nil, body: body)
  end
end

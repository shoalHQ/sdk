module Shoal
  # Check a callback really came from Shoal, then parse it. body is the raw request body (before any JSON parsing),
  # signature the Shoal-Signature header and secret your callback signing secret (whsec_...) from Settings → Callback.
  # Calls older than tolerance seconds are refused. Raises SignatureError.
  def self.verify_callback(body, signature, secret, tolerance: 300)
    raise SignatureError, "No Shoal-Signature header" if signature.nil? || signature.empty?

    parts = signature.split(",").filter_map { |p| p.split("=", 2) if p.include?("=") }.to_h
    t = parts["t"]
    v1 = parts["v1"]
    raise SignatureError, "Malformed Shoal-Signature header" unless t&.match?(/\A\d+\z/) && v1

    expected = OpenSSL::HMAC.hexdigest("SHA256", secret, "#{t}.#{body}")
    unless v1.length == expected.length && OpenSSL.fixed_length_secure_compare(expected, v1)
      raise SignatureError, "Signature doesn't match. Check you're using this organization's signing secret and the raw body."
    end
    raise SignatureError, "Callback is too old" if tolerance && ((Time.now.to_f * 1000) - t.to_i).abs > tolerance * 1000

    JSON.parse(body)
  end
end

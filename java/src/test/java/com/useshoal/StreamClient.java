package com.useshoal;

/** The Java side of testserver/drive.py: prints "ready", then "got <type> <n>" per event. */
public final class StreamClient {
    public static void main(String[] args) {
        Shoal shoal = Shoal.builder().baseUrl(System.getenv("SHOAL_TEST_STREAM_URL")).build();
        boolean[] ready = {false};
        try (EventStream s = shoal.stream(new EventStream.Options().agentId("a1").onConnect(() -> {
            if (!ready[0]) System.out.println("ready");
            ready[0] = true;
        }))) {
            s.forEach(e -> System.out.println("got " + e.get("type") + " " + ((java.util.Map<?, ?>) e.get("data")).get("n")));
        }
    }
}

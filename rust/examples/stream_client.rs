//! The Rust side of testserver/drive.py: prints "ready", then "got <type> <n>" per event.
use shoal::{Shoal, StreamOptions};

#[tokio::main]
async fn main() -> shoal::Result<()> {
    let shoal = Shoal::builder().base_url(std::env::var("SHOAL_TEST_STREAM_URL").unwrap()).build()?;
    let mut ready = false;
    let mut events = shoal.stream(StreamOptions {
        agent_id: Some("a1".into()),
        on_connect: Some(Box::new(move || {
            if !ready {
                println!("ready");
            }
            ready = true;
        })),
        ..Default::default()
    });
    while let Some(e) = events.next().await? {
        println!("got {} {}", e.kind, e.data["n"]);
    }
    Ok(())
}

// Precompiled with SiliconCraft's standalone scc.
pub fn get_demo(name: &str) -> Option<(&'static str, &'static [u8])> {
    Some(match name.to_ascii_lowercase().as_str() {
        "counter" => ("Counter Demo", include_bytes!("demos/counter.o")),
        "fibonacci" => ("Fibonacci Sequence", include_bytes!("demos/fibonacci.o")),
        "jingle_bells" => (
            "Jingle Bells Audio Demo",
            include_bytes!("demos/jingle_bells.o"),
        ),
        "framebuffer" | "graphics" => (
            "Framebuffer Graphics Demo",
            include_bytes!("demos/graphics.o"),
        ),
        "interrupt" | "timer" => (
            "Hardware Timer / Interrupt Demo",
            include_bytes!("demos/timer.o"),
        ),
        _ => return None,
    })
}

pub fn list_demos() -> &'static [&'static str] {
    &["counter", "fibonacci", "jingle_bells", "graphics", "timer"]
}

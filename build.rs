use std::{
    env,
    path::{Path, PathBuf},
    process::Command,
};

fn java_tool(name: &str) -> PathBuf {
    let executable = format!("{name}{}", env::consts::EXE_SUFFIX);
    env::var_os("JAVA_HOME").map_or_else(
        || PathBuf::from(&executable),
        |home| PathBuf::from(home).join("bin").join(&executable),
    )
}

fn run(command: &mut Command) {
    let status = command
        .status()
        .expect("Building the game renderer requires a Java 21 JDK with javac and jar");
    assert!(status.success(), "Game renderer build failed: {command:?}");
}

fn main() {
    println!("cargo:rerun-if-env-changed=JAVA_HOME");
    let source = Path::new("src/cpu/game");
    let files = [
        "VirtualGameEngine.java",
        "GameAssetFormats.java",
        "GameBridge.java",
    ];
    for file in files {
        println!("cargo:rerun-if-changed={}", source.join(file).display());
    }
    let output = PathBuf::from(env::var_os("OUT_DIR").expect("Cargo OUT_DIR"));
    let classes = output.join("renderer-classes");
    if classes.exists() {
        std::fs::remove_dir_all(&classes).expect("Clear old renderer classes");
    }
    std::fs::create_dir_all(&classes).expect("Create renderer class directory");
    run(Command::new(java_tool("javac"))
        .args(["--release", "21", "-encoding", "UTF-8", "-proc:none", "-d"])
        .arg(&classes)
        .args(files.map(|file| source.join(file))));
    run(Command::new(java_tool("jar"))
        .args(["--create", "--file"])
        .arg(output.join("game-renderer.jar"))
        .args([
            "--main-class",
            "games.jvrcruz.siliconcraft.vm.GameBridge",
            "-C",
        ])
        .arg(classes)
        .arg("."));
}

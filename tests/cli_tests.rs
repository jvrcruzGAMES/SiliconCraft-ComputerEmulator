use std::process::Command;

#[test]
fn cli_runs_precompiled_files_and_rejects_program_source() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("demo.asm");
    std::fs::write(&source, "OUT 42\nHLT\n").unwrap();
    let output = Command::new(env!("CARGO_BIN_EXE_siliconcraft-emulator"))
        .arg("--headless")
        .arg(&source)
        .output()
        .unwrap();
    assert_eq!(output.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&output.stderr).contains("precompiled .sc or SCBC .o"));

    let source_object = dir.path().join("text.o");
    std::fs::copy(&source, &source_object).unwrap();
    let output = Command::new(env!("CARGO_BIN_EXE_siliconcraft-emulator"))
        .arg("--headless")
        .arg(&source_object)
        .output()
        .unwrap();
    assert_eq!(output.status.code(), Some(1));

    let binary = dir.path().join("demo.o");
    let (_, bytes) = siliconcraft_emulator::demos::get_demo("counter").unwrap();
    std::fs::write(&binary, bytes).unwrap();
    let output = Command::new(env!("CARGO_BIN_EXE_siliconcraft-emulator"))
        .arg("--headless")
        .arg(binary)
        .output()
        .unwrap();
    assert!(output.status.success());
    let stdout = String::from_utf8(output.stdout).unwrap();
    assert!(stdout.contains("Count: 5"));
    assert!(stdout.contains("[EXECUTION HALTED]"));
}

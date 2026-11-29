use std::io::{BufWriter, Read, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::{env, path::PathBuf};

use crate::hardware::framebuffer::{FB_HEIGHT, FB_WIDTH};

pub(super) struct Engine {
    child: Child,
    input: BufWriter<ChildStdin>,
    output: ChildStdout,
    // Keep the bundled renderer available until the worker exits.
    _runtime: tempfile::TempDir,
}

impl Engine {
    pub fn start() -> Result<Self, String> {
        let runtime = tempfile::tempdir().map_err(|error| error.to_string())?;
        let jar = runtime.path().join("game-renderer.jar");
        std::fs::write(
            &jar,
            include_bytes!(concat!(env!("OUT_DIR"), "/game-renderer.jar")),
        )
        .map_err(|error| error.to_string())?;
        let executable = format!("java{}", env::consts::EXE_SUFFIX);
        let java = env::var_os("JAVA_HOME").map_or_else(
            || PathBuf::from(&executable),
            |home| PathBuf::from(home).join("bin").join(&executable),
        );
        let mut child = Command::new(java)
            .args(["-Djava.awt.headless=true", "-Xmx512m", "-jar"])
            .arg(jar)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .map_err(|error| {
                format!("Could not start game engine (Java 21 or later is required): {error}")
            })?;
        let input = BufWriter::new(child.stdin.take().unwrap());
        let output = child.stdout.take().unwrap();
        let mut engine = Self {
            child,
            input,
            output,
            _runtime: runtime,
        };
        if engine.read_value().map_err(communication_error)? != 0x5343474d {
            return Err("Invalid game engine handshake".into());
        }
        Ok(engine)
    }

    pub fn invoke(
        &mut self,
        kind: u8,
        op: u8,
        args: &[i32; 9],
        payload: &[u8],
    ) -> Result<(i32, Option<Vec<u32>>), String> {
        self.input
            .write_all(&[kind, op])
            .map_err(communication_error)?;
        for arg in args {
            self.input
                .write_all(&arg.to_be_bytes())
                .map_err(communication_error)?;
        }
        self.input
            .write_all(&(payload.len() as u32).to_be_bytes())
            .map_err(communication_error)?;
        self.input.write_all(payload).map_err(communication_error)?;
        self.input.flush().map_err(communication_error)?;

        let mut success = [0];
        self.output
            .read_exact(&mut success)
            .map_err(communication_error)?;
        if success == [0] {
            return Err("Game engine rejected the operation".into());
        }
        let result = self.read_value().map_err(communication_error)?;
        let frame = if kind == 3 && op == 6 {
            let mut bytes = vec![0; FB_WIDTH * FB_HEIGHT * 4];
            self.output
                .read_exact(&mut bytes)
                .map_err(communication_error)?;
            Some(
                bytes
                    .chunks_exact(4)
                    .map(|pixel| u32::from_le_bytes(pixel.try_into().unwrap()))
                    .collect(),
            )
        } else {
            None
        };
        Ok((result, frame))
    }

    fn read_value(&mut self) -> std::io::Result<i32> {
        let mut bytes = [0; 4];
        self.output.read_exact(&mut bytes)?;
        Ok(i32::from_be_bytes(bytes))
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn communication_error(error: std::io::Error) -> String {
    format!("Game engine communication failed: {error}")
}

pub(super) fn math(op: i32, [a, b, c, d]: [i32; 4]) -> i32 {
    let round = |num: f64| (num + 0.5).floor() as i64 as i32;
    match op {
        0 => round(f64::from(a).to_radians().sin() * 1000.0),
        1 => round(f64::from(a).to_radians().cos() * 1000.0),
        2 => round(f64::from(a).atan2(f64::from(b)).to_degrees()),
        3 => round((f64::from(c) - f64::from(a)).hypot(f64::from(d) - f64::from(b))),
        4 => a.wrapping_add(round(
            f64::from(b.wrapping_sub(a)) * (f64::from(c) / 1000.0),
        )),
        5 => b.max(c.min(a)),
        6 => a.max(0).isqrt(),
        _ => 0,
    }
}

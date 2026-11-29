pub mod window;
pub mod cpu;
pub mod hardware;
pub mod demos;

pub use cpu::{VirtualCpu, State, CpuContext, InterruptEvent};
pub use cpu::instruction::{Opcode, Register, Operand, CompiledInstruction};
pub use hardware::{Ram, StorageSubsystem, Framebuffer, AudioSubsystem};


pub use window::{EmulatorWindow, run_emulator_window};


#[cfg(test)]
extern crate self as siliconcraft_emulator;

#[cfg(test)]
mod tests;

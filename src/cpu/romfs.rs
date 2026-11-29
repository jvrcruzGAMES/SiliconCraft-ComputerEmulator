use std::{collections::HashMap, ops::Range};

#[derive(Default)]
pub(super) struct RomFs {
    bytes: Vec<u8>,
    entries: Vec<(String, Range<usize>)>,
    handles: HashMap<String, i32>,
}

impl RomFs {
    pub fn decode(raw: &[u8]) -> Result<Self, String> {
        if raw.is_empty() {
            return Ok(Self::default());
        }
        if raw.len() < 16 || raw.len() > 16 * 1024 * 1024 || &raw[..6] != b"ROMF\x01\0" {
            return Err("Invalid ROMFS image header or size".into());
        }
        let u32_at =
            |offset| u32::from_le_bytes(raw[offset..offset + 4].try_into().unwrap()) as usize;
        let count = u32_at(8);
        let payload_start = u32_at(12);
        if count > 65_535 || 16 + count * 16 > payload_start || payload_start > raw.len() {
            return Err("Invalid ROMFS directory".into());
        }
        let directory_end = 16 + count * 16;
        let mut entries = Vec::with_capacity(count);
        let mut handles = HashMap::with_capacity(count);
        let mut total_path_bytes = 0;
        for offset in (16..directory_end).step_by(16) {
            let start = u32_at(offset);
            let len = u16::from_le_bytes(raw[offset + 4..offset + 6].try_into().unwrap()) as usize;
            total_path_bytes += len;
            let path = raw
                .get(start..start.saturating_add(len))
                .filter(|_| {
                    start >= directory_end
                        && start + len <= payload_start
                        && total_path_bytes <= raw.len()
                })
                .ok_or("Invalid ROMFS path bounds")?;
            let name =
                normalize(std::str::from_utf8(path).map_err(|_| "Invalid ROMFS path encoding")?)
                    .ok_or("Invalid ROMFS path")?;
            let start = u32_at(offset + 8);
            let end = start
                .checked_add(u32_at(offset + 12))
                .filter(|&end| start >= payload_start && end <= raw.len())
                .ok_or("Invalid ROMFS payload bounds")?;
            if handles
                .insert(name.clone(), entries.len() as i32 + 1)
                .is_some()
            {
                return Err("Duplicate ROMFS path".into());
            }
            entries.push((name, start..end));
        }
        Ok(Self {
            bytes: raw.to_vec(),
            entries,
            handles,
        })
    }

    pub fn count(&self) -> i32 {
        self.entries.len() as i32
    }

    pub fn open(&self, name: &str) -> i32 {
        normalize(name)
            .and_then(|name| self.handles.get(&name).copied())
            .unwrap_or(-1)
    }

    pub fn name(&self, index: i32) -> Option<&str> {
        self.entries
            .get(index as usize)
            .map(|entry| entry.0.as_str())
    }

    pub fn data(&self, handle: i32) -> Option<&[u8]> {
        let index = handle.checked_sub(1)? as usize;
        self.entries
            .get(index)
            .map(|entry| &self.bytes[entry.1.clone()])
    }
}

fn normalize(path: &str) -> Option<String> {
    let path = path.trim();
    if path.chars().any(|ch| ch.is_ascii_control()) {
        return None;
    }
    let mut normalized = String::new();
    for item in path.split(['/', '\\']).filter(|item| !item.is_empty()) {
        if matches!(item, "." | "..") {
            return None;
        }
        if !normalized.is_empty() {
            normalized.push('/');
        }
        normalized.push_str(item);
    }
    (!normalized.is_empty() && normalized.len() <= 65_535).then_some(normalized)
}

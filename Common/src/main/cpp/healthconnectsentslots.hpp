#pragma once

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <string>
#include <string_view>
#include <system_error>
#include <utility>
#include <vector>

// Which poll slots of a sensor held a reading when the Health Connect export passed them, one
// bit each. The export goes by a cursor (healthconnectiter), so a reading that fills an empty
// slot behind it, as a Dexcom backfill does, was never sent. Moving the cursor back would send
// everything after that slot again, and Health Connect keeps such copies. Instead, a reading
// behind the cursor without its bit is late, and is sent once, on its own.
//
// Libre 3 and Ottai do without: their records have an ID for each slot, and their cursor is
// moved back (HealthConnectBackfillProgress).
//
// Outside info.dat, whose layout stays as it is. Call under SensorGlucoseData::pollWriteMutex().
class HealthConnectSentSlots {
  std::vector<uint8_t> bits;
  bool changed = false;

  static std::string path(std::string_view directory) {
    return std::string(directory) + "/healthconnect-sent.dat";
  }

  // The number of bytes that follow comes first, so a file cut short is not taken for one
  // that says nothing was sent.
  bool load(std::string_view directory) {
    auto *file = std::fopen(path(directory).c_str(), "rb");
    if (!file)
      return false;
    uint32_t size = 0;
    bool whole = std::fread(&size, sizeof(size), 1, file) == 1 && size <= (UINT16_MAX + 1) / 8;
    if (whole) {
      bits.resize(size);
      whole = std::fread(bits.data(), 1, size, file) == size && std::fgetc(file) == EOF;
    }
    std::fclose(file);
    if (!whole)
      bits.clear();
    return whole;
  }

public:
  // Without a file, from an export that did not keep one: every reading behind the cursor
  // counts as sent. Those records have no ID, so one sent again would be a second copy.
  template <class HasReading>
  static HealthConnectSentSlots open(std::string_view directory, int cursor, HasReading hasReading) {
    HealthConnectSentSlots slots;
    if (!slots.load(directory)) {
      for (int slot = 0; slot < cursor; ++slot)
        slots.set(slot, hasReading(slot));
    }
    return slots;
  }

  bool save(std::string_view directory) {
    if (!changed)
      return true;
    const std::string name = path(directory), next = name + ".new";
    auto *file = std::fopen(next.c_str(), "wb");
    if (!file)
      return false;
    const auto size = static_cast<uint32_t>(bits.size());
    const bool written = std::fwrite(&size, sizeof(size), 1, file) == 1 &&
                         std::fwrite(bits.data(), 1, size, file) == size;
    const bool closed = std::fclose(file) == 0;
    std::error_code failure;
    if (written && closed)
      std::filesystem::rename(next, name, failure);
    if (!written || !closed || failure) {
      std::remove(next.c_str());
      return false;
    }
    changed = false;
    return true;
  }

  bool sent(int slot) const {
    const size_t byte = static_cast<size_t>(slot) / 8;
    return slot >= 0 && byte < bits.size() && (bits[byte] >> (slot % 8) & 1);
  }

  void set(int slot, bool value) {
    if (slot < 0 || slot > UINT16_MAX || sent(slot) == value)
      return;
    const size_t byte = static_cast<size_t>(slot) / 8;
    if (byte >= bits.size())
      bits.resize(byte + 1);
    bits[byte] ^= static_cast<uint8_t>(1u << (slot % 8));
    changed = true;
  }

  // A reading moves to another slot. At or past the cursor it was not sent, whatever its bit.
  void move(int from, int to, int cursor) {
    set(to, from < cursor && sent(from));
    set(from, false);
  }

  // The export is about to send [start, end). A slot filled after this look may miss the
  // batch, so it is late once the cursor has passed it. If the batch did hold it, its record
  // has the same ID and takes the place of the first. False when the look could not be kept.
  template <class HasReading>
  static bool begin(std::string_view directory, int start, int end, HasReading hasReading) {
    auto slots = open(directory, start, hasReading);
    for (int slot = start; slot < end; ++slot)
      slots.set(slot, hasReading(slot));
    return slots.save(directory);
  }

  // The first run of late readings behind the cursor: its slot and its length, 0 for none.
  template <class HasReading>
  static std::pair<int, int> late(std::string_view directory, int cursor, int longest,
                                  HasReading hasReading) {
    const auto slots = open(directory, cursor, hasReading);
    const auto isLate = [&](int slot) { return !slots.sent(slot) && hasReading(slot); };
    int start = 0;
    while (start < cursor && !isLate(start))
      ++start;
    int end = start;
    while (end < cursor && end - start < longest && isLate(end))
      ++end;
    return {start, end - start};
  }

  // Health Connect has the late readings of [start, start + count). False when that could not
  // be kept: they are sent again, under the same IDs.
  template <class HasReading>
  static bool written(std::string_view directory, int start, int count, int cursor,
                      HasReading hasReading) {
    auto slots = open(directory, cursor, hasReading);
    for (int slot = start; slot < start + count; ++slot)
      slots.set(slot, true);
    return slots.save(directory);
  }

  // The poll window starts at another time and is filled again from slot 0. What goes behind
  // the cursor there was exported from the old window.
  static bool rebased(std::string_view directory, int cursor) {
    HealthConnectSentSlots slots;
    if (!slots.load(directory) && cursor <= 0)
      return true;
    const int known = static_cast<int>(slots.bits.size() * 8);
    for (int slot = 0; slot < std::max(known, cursor); ++slot)
      slots.set(slot, slot < cursor);
    return slots.save(directory);
  }
};

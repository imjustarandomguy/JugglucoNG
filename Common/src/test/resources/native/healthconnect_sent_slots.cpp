#include "healthconnectsentslots.hpp"

#include <array>
#include <chrono>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <map>
#include <thread>

#define CHECK(condition)                                                       \
  do {                                                                         \
    if (!(condition)) {                                                        \
      std::cerr << __LINE__ << ": " #condition "\n";                           \
      std::exit(1);                                                            \
    }                                                                          \
  } while (false)

// Windows does not replace a file that a scanner has open for a moment. Each of these saves
// can be repeated.
template <class Save> void keep(Save save) {
  for (int tries = 0; !save(); ++tries) {
    CHECK(tries < 200);
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
}

// A sensor's poll slots and what Health Connect was sent of them, by slot.
struct Sensor {
  std::string directory;
  std::array<bool, 400> reading{};
  int cursor = 0;
  int pollcount = 0;
  std::map<int, int> copies;

  explicit Sensor(const std::string &path) : directory(path) {
    std::filesystem::remove_all(path);
    std::filesystem::create_directories(path);
  }
  auto has() const {
    return [this](int slot) { return slot < pollcount && reading[slot]; };
  }
  void store(int slot) {
    reading[slot] = true;
    pollcount = std::max(pollcount, slot + 1);
  }
  void store(int from, int to) {
    for (int slot = from; slot < to; ++slot)
      store(slot);
  }
  // An export that keeps a cursor and nothing else.
  void exportWithCursorOnly() {
    for (; cursor < pollcount; ++cursor)
      if (reading[cursor])
        ++copies[cursor];
  }
  template <class During> void exportNow(During during) {
    const int end = pollcount;
    keep([&] { return HealthConnectSentSlots::begin(directory, cursor, end, has()); });
    std::vector<int> batch;
    for (int slot = cursor; slot < end; ++slot)
      if (reading[slot])
        batch.push_back(slot);
    during();
    for (const int slot : batch)
      ++copies[slot];
    cursor = end;
    sendLate();
  }
  void exportNow() {
    exportNow([] {});
  }
  void sendLate() {
    for (;;) {
      const auto [start, count] = HealthConnectSentSlots::late(directory, cursor, 50, has());
      if (!count)
        return;
      CHECK(count <= 50);
      for (int slot = start; slot < start + count; ++slot) {
        CHECK(reading[slot]);
        ++copies[slot];
      }
      keep([&, start = start, count = count] {
        return HealthConnectSentSlots::written(directory, start, count, cursor, has());
      });
    }
  }
  bool everyReadingSentOnce() const {
    for (int slot = 0; slot < pollcount; ++slot) {
      const auto sent = copies.find(slot);
      if ((sent == copies.end() ? 0 : sent->second) != (reading[slot] ? 1 : 0))
        return false;
    }
    return true;
  }
};

int main(int, char **argv) {
  const std::string root = argv[1];
  {
    Sensor sensor(root + "/backfill");
    sensor.store(100);
    sensor.exportNow();
    CHECK(sensor.everyReadingSentOnce());
    // A backfill reaches behind the first live reading, longer than one run.
    sensor.store(10, 90);
    sensor.store(101);
    sensor.exportNow();
    CHECK(sensor.everyReadingSentOnce());
    CHECK(sensor.cursor == 102);
    // The gap it left fills later, and a slot written again is no late reading.
    sensor.store(90, 100);
    sensor.store(50);
    sensor.exportNow();
    sensor.exportNow();
    CHECK(sensor.everyReadingSentOnce());
  }
  {
    // A slot that fills while a batch is on its way is not in it: it is late afterwards.
    Sensor sensor(root + "/during");
    sensor.store(0, 20);
    sensor.store(30, 40);
    sensor.exportNow([&] { sensor.store(25); });
    CHECK(sensor.copies[25] == 1);
    CHECK(sensor.everyReadingSentOnce());
    // One stored past the batch goes with the next.
    sensor.store(40);
    sensor.exportNow([&] { sensor.store(41); });
    CHECK(sensor.copies.count(41) == 0);
    sensor.exportNow();
    CHECK(sensor.everyReadingSentOnce());
  }
  {
    // The first export after an update: what the cursor passed is taken as sent, and nothing
    // of it goes again. A slot still empty then can fill later.
    Sensor sensor(root + "/update");
    sensor.store(0, 50);
    sensor.store(60, 100);
    sensor.exportWithCursorOnly();
    CHECK(HealthConnectSentSlots::late(sensor.directory, sensor.cursor, 50, sensor.has()).second == 0);
    sensor.exportNow();
    sensor.store(50, 60);
    sensor.store(100);
    sensor.exportNow();
    CHECK(sensor.everyReadingSentOnce());
  }
  {
    // A file cut short says nothing, so nothing is sent again.
    Sensor sensor(root + "/cut");
    sensor.store(0, 100);
    sensor.exportNow();
    const auto file = sensor.directory + "/healthconnect-sent.dat";
    for (const auto size : {std::filesystem::file_size(file) - 1, std::uintmax_t{0}}) {
      std::filesystem::resize_file(file, size);
      sensor.store(sensor.pollcount);
      sensor.exportNow();
      CHECK(sensor.everyReadingSentOnce());
    }
  }
  {
    // A window that starts 30 slots later is filled again: only what the old one had not
    // reached is new.
    Sensor sensor(root + "/rebased");
    sensor.store(0, 100);
    sensor.exportNow();
    sensor.reading.fill(false);
    sensor.pollcount = 0;
    sensor.cursor = 70;
    sensor.copies.clear();
    keep([&] { return HealthConnectSentSlots::rebased(sensor.directory, sensor.cursor); });
    sensor.store(40, 60);
    sensor.sendLate();
    sensor.store(0, 40);
    sensor.store(60, 72);
    sensor.exportNow();
    CHECK(sensor.copies == (std::map<int, int>{{70, 1}, {71, 1}}));
    // A sensor that never exported gets no file.
    Sensor unused(root + "/unused");
    CHECK(HealthConnectSentSlots::rebased(unused.directory, 0));
    CHECK(std::filesystem::is_empty(unused.directory));
  }
  {
    // A reading moved to its own slot: sent only if it had not been from the old one.
    Sensor sensor(root + "/moved");
    sensor.store(0, 100);
    sensor.reading[20] = sensor.reading[30] = false;
    sensor.exportNow();
    sensor.store(100, 160);
    sensor.reading[90] = sensor.reading[150] = false;
    auto slots = HealthConnectSentSlots::open(sensor.directory, sensor.cursor, sensor.has());
    sensor.reading[20] = sensor.reading[30] = true;
    slots.move(90, 20, sensor.cursor);
    slots.move(150, 30, sensor.cursor);
    keep([&] { return slots.save(sensor.directory); });
    const auto late = HealthConnectSentSlots::late(sensor.directory, sensor.cursor, 50, sensor.has());
    CHECK(late.first == 30 && late.second == 1);
  }
}

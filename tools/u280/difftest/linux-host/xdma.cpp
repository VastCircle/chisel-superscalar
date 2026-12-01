/***************************************************************************************
* Copyright (c) 2025 Beijing Institute of Open Source Chip (BOSC)
* Copyright (c) 2020-2025 Institute of Computing Technology, Chinese Academy of Sciences
*
* DiffTest is licensed under Mulan PSL v2.
* You can use this software according to the terms and conditions of the Mulan PSL v2.
* You may obtain a copy of Mulan PSL v2 at:
*          http://license.coscl.org.cn/MulanPSL2
*
* THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
* EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
* MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
*
* See the Mulan PSL v2 for more details.
***************************************************************************************/
#include "xdma.h"
#include "difftest-dpic.h"
#include "mpool.h"
#include "ram.h"
#include <execinfo.h>
#include <fcntl.h>
#include <fstream>
#include <iostream>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

namespace {
int xdma_device_id = 0;

void select_xdma_device() {
  const char *value = std::getenv("DIFFTEST_XDMA_ID");
  if (value == nullptr || *value == '\0') {
    return;
  }

  char *end = nullptr;
  long id = std::strtol(value, &end, 10);
  if (end == value || *end != '\0' || id < 0 || id > 255) {
    std::cerr << "Invalid DIFFTEST_XDMA_ID: " << value << std::endl;
    std::exit(EXIT_FAILURE);
  }
  xdma_device_id = static_cast<int>(id);
}

std::string xdma_path(const std::string &suffix) {
  return "/dev/xdma" + std::to_string(xdma_device_id) + suffix;
}
} // namespace

void signal_handler(int sig) {
  void *array[20];
  size_t size;
  size = backtrace(array, 20);

  fprintf(stderr, "Error: signal %d:\n", sig);
  backtrace_symbols_fd(array, size, STDERR_FILENO);
  exit(1);
}

template <typename Func, typename Obj, typename... Args> void thread_wrapper(Func func, Obj obj, Args... args) {
  signal(SIGSEGV, signal_handler);
  (obj->*func)(args...);
}

void handle_sigint(int sig) {
  printf("handle sigint unlink pcie success, exit fpga-host!\n");
  exit(1);
}

#ifdef U280_DIFFTEST
namespace {
constexpr size_t dpi_batch_info_entries = 50;
#ifndef U280_DIFFTEST_BATCH_INFO_ENTRIES
#define U280_DIFFTEST_BATCH_INFO_ENTRIES 50
#endif
constexpr size_t u280_batch_info_entries = U280_DIFFTEST_BATCH_INFO_ENTRIES;
constexpr size_t u280_batch_data_offset = u280_batch_info_entries * 2;

size_t u280_record_size(uint8_t id) {
  switch (id) {
  case 0: return sizeof(DifftestCSRState) + 1;
  case 1: return sizeof(DifftestInstrCommit) + 2;
  case 2: return sizeof(DifftestCommitData) + 2;
  case 3: return sizeof(DifftestArchIntRegState) + 1;
  case 4: return sizeof(DifftestArchEvent) + 1;
  case 5: return sizeof(DifftestTrapEvent) + 1;
  default: return 0;
  }
}

bool validate_u280_batch(const DmaDiffPackge &package, size_t slot) {
  constexpr uint8_t max_batch_id = 7;
  constexpr uint8_t max_batch_num = CONFIG_DIFFTEST_BATCH_SIZE;
  const auto *batch = package.diff_packge;
  size_t data_offset = u280_batch_data_offset;
  for (size_t i = 0; i < u280_batch_info_entries; i++) {
    const uint8_t num = batch[i * 2];
    const uint8_t id = batch[i * 2 + 1];
    if (id > max_batch_id || num > max_batch_num) {
      fprintf(stderr,
              "U280 invalid BatchInfo: slot=%zu entry=%zu id=%u num=%u "
              "(limits id<=%u num<=%u)\n",
              slot, i, static_cast<unsigned>(id), static_cast<unsigned>(num),
              static_cast<unsigned>(max_batch_id), static_cast<unsigned>(max_batch_num));
      return false;
    }
    const size_t record_size = u280_record_size(id);
    if (id == 6 || id == 7) continue;
    if (record_size == 0) return false;
    const size_t bytes = static_cast<size_t>(num) * record_size;
    if (data_offset + bytes > CONFIG_DIFFTEST_BATCH_BYTELEN) {
      fprintf(stderr,
              "U280 Batch payload overflow: slot=%zu entry=%zu id=%u num=%u "
              "offset=%zu bytes=%zu limit=%u\n",
              slot, i, static_cast<unsigned>(id), static_cast<unsigned>(num),
              data_offset, bytes, CONFIG_DIFFTEST_BATCH_BYTELEN);
      return false;
    }
    for (size_t j = 0; j < num; j++) {
      const auto *record = batch + data_offset + j * record_size;
      const uint8_t coreid = record[record_size - ((id == 1 || id == 2) ? 2 : 1)];
      if (id == 5 && (record[0] > 1 || record[17] > 1)) {
        fprintf(stderr,
                "U280 invalid TrapEvent flags: slot=%zu entry=%zu "
                "hasTrap=%u hasWFI=%u\n",
                slot, i, static_cast<unsigned>(record[0]),
                static_cast<unsigned>(record[17]));
        fprintf(stderr, "U280 TrapEvent bytes:");
        for (size_t k = 0; k < record_size; k++) {
          fprintf(stderr, " %02x", record[k]);
        }
        fprintf(stderr, "\n");
        return false;
      }
      if (coreid >= NUM_CORES) {
        fprintf(stderr,
                "U280 Batch coreid out of range: slot=%zu entry=%zu id=%u "
                "record=%zu coreid=%u\n",
                slot, i, static_cast<unsigned>(id), j,
                static_cast<unsigned>(coreid));
        return false;
      }
      if ((id == 1 || id == 2) && record[record_size - 1] >= CONFIG_DIFF_COMMIT_WIDTH) {
        fprintf(stderr,
                "U280 Batch commit index out of range: slot=%zu entry=%zu id=%u "
                "record=%zu index=%u\n",
                slot, i, static_cast<unsigned>(id), j,
                static_cast<unsigned>(record[record_size - 1]));
        return false;
      }
    }
    data_offset += bytes;
  }
  return true;
}

void process_u280_batch(const DmaDiffPackge &package) {
  if (u280_batch_info_entries == dpi_batch_info_entries) {
    v_difftest_Batch(const_cast<uint8_t *>(package.diff_packge));
    return;
  }

  const auto *source = package.diff_packge;
  size_t source_data_offset = u280_batch_data_offset;
  for (size_t first_entry = 0; first_entry < u280_batch_info_entries;
       first_entry += dpi_batch_info_entries) {
    uint8_t normalized[CONFIG_DIFFTEST_BATCH_BYTELEN] = {};
    size_t normalized_data_offset = dpi_batch_info_entries * 2;
    const size_t end_entry = first_entry + dpi_batch_info_entries < u280_batch_info_entries
                                 ? first_entry + dpi_batch_info_entries
                                 : u280_batch_info_entries;
    for (size_t entry = first_entry; entry < end_entry; entry++) {
      const uint8_t num = source[entry * 2];
      const uint8_t id = source[entry * 2 + 1];
      const size_t normalized_entry = entry - first_entry;
      normalized[normalized_entry * 2] = num;
      normalized[normalized_entry * 2 + 1] = id;
      const size_t record_size = u280_record_size(id);
      if (record_size == 0) continue;
      const size_t bytes = static_cast<size_t>(num) * record_size;
      memcpy(normalized + normalized_data_offset, source + source_data_offset, bytes);
      normalized_data_offset += bytes;
      source_data_offset += bytes;
    }
    v_difftest_Batch(normalized);
  }
}

void dump_u280_frame_if_requested(const FpgaPackgeHead *package) {
  const char *path = std::getenv("DIFFTEST_XDMA_DUMP");
  if (path == nullptr || *path == '\0') {
    return;
  }
  std::ofstream dump(path, std::ios::binary);
  if (!dump) {
    fprintf(stderr, "Failed to open DIFFTEST_XDMA_DUMP path: %s\n", path);
    return;
  }
  dump.write(reinterpret_cast<const char *>(package), sizeof(FpgaPackgeHead));
  if (!dump) {
    fprintf(stderr, "Failed to write U280 C2H frame to: %s\n", path);
    return;
  }
    fprintf(stderr, "Saved U280 C2H frame to %s (%zu bytes)\n", path,
          sizeof(FpgaPackgeHead));
}
} // namespace
#endif // U280_DIFFTEST

FpgaXdma::FpgaXdma()
#ifdef USE_THREAD_MEMPOOL
    : xdma_mempool(sizeof(FpgaPackgeHead))
#endif // USE_THREAD_MEMPOOL
{
  signal(SIGINT, handle_sigint);
#ifdef U280_DIFFTEST
  signal(SIGSEGV, signal_handler);
#endif
  select_xdma_device();
  std::cout << "Using XDMA device index " << xdma_device_id << std::endl;
  for (int i = 0; i < CONFIG_DMA_CHANNELS; i++) {
    std::string c2h_device = xdma_path("_c2h_" + std::to_string(i));
#ifdef FPGA_SIM
    xdma_sim_open(i, true);
#else
    xdma_c2h_fd[i] = open(c2h_device.c_str(), O_RDONLY);
    if (xdma_c2h_fd[i] == -1) {
      std::cout << c2h_device << std::endl;
      perror("Failed to open XDMA device");
      exit(-1);
    }
    std::cout << "XDMA link " << c2h_device << std::endl;
#endif // FPGA_SIM
  }
#ifdef CONFIG_USE_XDMA_H2C
  std::string h2c_device = xdma_path("_h2c_0");
  xdma_h2c_fd = open(h2c_device.c_str(), O_WRONLY);
  if (xdma_h2c_fd == -1) {
    std::cout << h2c_device << std::endl;
    perror("Failed to open XDMA device");
    exit(-1);
  }
  std::cout << "XDMA link " << h2c_device << std::endl;
#endif
}

// write xdma_bypass memory or xdma_user
void FpgaXdma::device_write(bool is_bypass, const char *workload, uint64_t addr, uint64_t value) {
  uint64_t pg_size = sysconf(_SC_PAGE_SIZE);
  uint64_t size = !is_bypass ? 0x1000 : 0x100000;
  uint64_t aligned_size = (size + 0xffful) & ~0xffful;
  uint64_t base = addr & ~0xffful;
  uint32_t offset = addr & 0xfffu;
  int fd = -1;

  if (base % pg_size != 0) {
    printf("base must be a multiple of system page size\n");
    exit(-1);
  }

  std::string device_path = xdma_path(is_bypass ? "_bypass" : "_user");
  fd = open(device_path.c_str(), O_RDWR | O_SYNC);
  if (fd < 0) {
    printf("Failed to open %s\n", device_path.c_str());
    exit(-1);
  }

  void *m_ptr = mmap(nullptr, aligned_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, base);
  if (m_ptr == MAP_FAILED) {
    close(fd);
    printf("failed to mmap\n");
    exit(-1);
  }

  if (is_bypass) {
    if (simMemory->get_img_size() > aligned_size && !getenv("U280_PRELOADED_HIGH_DDR")) {
      printf("The loaded workload size exceeds the xdma bypass size");
      exit(-1);
    }
    const auto *image = reinterpret_cast<const uint8_t *>(simMemory->as_ptr());
    const size_t image_size = std::min<size_t>(simMemory->get_img_size(), aligned_size);
    auto *bar = static_cast<char *>(m_ptr) + offset;
    memcpy(bar, image, image_size);

#ifdef U280_DIFFTEST
    // Drain posted BAR writes before releasing the CPU, then verify the DDR image.
    __sync_synchronize();
    const auto *bar_words = reinterpret_cast<volatile const uint32_t *>(bar);
    const size_t word_count = image_size / sizeof(uint32_t);
    for (size_t i = 0; i < word_count; i++) {
      uint32_t expected;
      memcpy(&expected, image + i * sizeof(uint32_t), sizeof(expected));
      const uint32_t actual = bar_words[i];
      if (actual != expected) {
        fprintf(stderr, "U280 bypass readback mismatch at byte offset 0x%zx: "
                        "expected 0x%08x, got 0x%08x\n",
                i * sizeof(uint32_t), expected, actual);
        exit(EXIT_FAILURE);
      }
    }
    const size_t remainder = image_size % sizeof(uint32_t);
    if (remainder != 0) {
      const auto *bar_bytes = reinterpret_cast<volatile const uint8_t *>(bar);
      for (size_t i = word_count * sizeof(uint32_t); i < image_size; i++) {
        const uint8_t actual = bar_bytes[i];
        if (actual != image[i]) {
          fprintf(stderr, "U280 bypass readback mismatch at byte offset 0x%zx: "
                          "expected 0x%02x, got 0x%02x\n",
                  i, image[i], actual);
          exit(EXIT_FAILURE);
        }
      }
    }
    __sync_synchronize();
    printf("U280 bypass readback OK (%zu bytes)\n", image_size);
#endif
  } else {
    auto *registers = static_cast<volatile uint32_t *>(m_ptr);
    registers[offset >> 2] = value;
#ifdef U280_DIFFTEST
    __sync_synchronize();
    const uint32_t actual = registers[offset >> 2];
    constexpr uint32_t reset_mask = 0x3;
    if ((actual & reset_mask) != (value & reset_mask)) {
      fprintf(stderr, "U280 GPIO reset readback mismatch: wrote 0x%x, read 0x%x\n",
              static_cast<unsigned>(value & reset_mask),
              static_cast<unsigned>(actual & reset_mask));
      exit(EXIT_FAILURE);
    }
    printf("U280 GPIO reset bits write=0x%x read=0x%x\n",
           static_cast<unsigned>(value & reset_mask),
           static_cast<unsigned>(actual & reset_mask));
#endif
  }

  munmap(m_ptr, aligned_size);
  close(fd);
}

#ifdef USE_THREAD_MEMPOOL
void FpgaXdma::start_transmit_thread() {
  for (int i = 0; i < CONFIG_DMA_CHANNELS; i++) {
    printf("start channel %d \n", i);
    receive_thread[i] = std::thread(thread_wrapper<decltype(&FpgaXdma::read_xdma_thread), FpgaXdma *, int>,
                                    &FpgaXdma::read_xdma_thread, this, i);
  }
  process_thread = std::thread(thread_wrapper<decltype(&FpgaXdma::write_difftest_thread), FpgaXdma *>,
                               &FpgaXdma::write_difftest_thread, this);
}

void FpgaXdma::stop_thansmit_thread() {
  for (int i = 0; i < CONFIG_DMA_CHANNELS; i++) {
    if (receive_thread[i].joinable())
      receive_thread[i].join();
#ifdef FPGA_SIM
    xdma_sim_close(i);
#else
    close(xdma_c2h_fd[i]);
#endif // FPGA_SIM
  }

  if (process_thread.joinable())
    process_thread.join();
#ifdef CONFIG_USE_XDMA_H2C
  close(xdma_h2c_fd);
#endif
}

void FpgaXdma::read_xdma_thread(int channel) {
  size_t mem_get_idx = 0;
  while (running) {
    char *mem = xdma_mempool.get_free_chunk(&mem_get_idx);
#ifdef FPGA_SIM
    size_t size = xdma_sim_read(channel, mem, sizeof(FpgaPackgeHead));
#else
    size_t size = read(xdma_c2h_fd[channel], mem, sizeof(FpgaPackgeHead));
#endif // FPGA_SIM
    if (xdma_mempool.write_free_chunk(mem[0], mem_get_idx) == false) {
      printf("It should not be the case that no available block can be found\n");
      assert(0);
    }
  }
}

void FpgaXdma::write_difftest_thread() {
  FpgaPackgeHead *packge;
  uint8_t recv_count = 0;
  xdma_mempool.wait_mempool_start();
  while (running) {
    packge = reinterpret_cast<FpgaPackgeHead *>(xdma_mempool.read_busy_chunk());
    if (packge == nullptr) {
      printf("Failed to read data from the XDMA memory pool\n");
      assert(0);
    }
    if (packge->diff_packge[0].packge_idx != recv_count) {
      printf("read mempool idx failed, packge_idx %d need_idx %d\n", packge->diff_packge[0].packge_idx, recv_count);
      assert(0);
    }
    recv_count++;
    // packge unpack
    for (size_t i = 0; i < DMA_PACKGE_NUM; i++) {
      v_difftest_Batch(packge->diff_packge[i].diff_packge);
    }
    xdma_mempool.set_free_chunk();
  }
}

#else
void *posix_memalignd_malloc(size_t size) {
  void *ptr = nullptr;
  int ret = posix_memalign(&ptr, 4096, size);
  if (ret != 0) {
    perror("posix_memalign failed");
    return nullptr;
  }
  return ptr;
}
void FpgaXdma::read_and_process() {
  printf("start channel 0\n");
  FpgaPackgeHead *packge = (FpgaPackgeHead *)posix_memalignd_malloc(sizeof(FpgaPackgeHead));
  memset(packge, 0, sizeof(FpgaPackgeHead));
#ifdef U280_DIFFTEST
  auto *read_chunk = static_cast<char *>(posix_memalignd_malloc(sizeof(FpgaPackgeHead)));
  if (read_chunk == nullptr) {
    free(packge);
    fprintf(stderr, "Failed to allocate aligned U280 C2H staging buffer\n");
    exit(EXIT_FAILURE);
  }
  reader_ready.store(true, std::memory_order_release);
#endif
  bool debug_first_frame = true;
  while (running) {
#ifdef U280_DIFFTEST
    size_t bytes_read = 0;
    while (bytes_read < sizeof(FpgaPackgeHead)) {
      ssize_t chunk_size;
#ifdef FPGA_SIM
      chunk_size = xdma_sim_read(0, read_chunk, sizeof(FpgaPackgeHead) - bytes_read);
#else
      chunk_size = read(xdma_c2h_fd[0], read_chunk, sizeof(FpgaPackgeHead) - bytes_read);
#endif // FPGA_SIM
      if (chunk_size < 0) {
        perror("XDMA C2H read failed");
        exit(EXIT_FAILURE);
      }
      if (chunk_size == 0) {
        fprintf(stderr, "XDMA C2H returned an empty chunk after %zu bytes\n", bytes_read);
        exit(EXIT_FAILURE);
      }
      static unsigned debug_chunks = 0;
      if (debug_chunks < 32) {
        fprintf(stderr, "U280 C2H read chunk: %zd bytes (%zu/%zu)\n", chunk_size,
                bytes_read + static_cast<size_t>(chunk_size), sizeof(FpgaPackgeHead));
        debug_chunks++;
      }
      memcpy(reinterpret_cast<char *>(packge) + bytes_read, read_chunk,
             static_cast<size_t>(chunk_size));
      bytes_read += static_cast<size_t>(chunk_size);
    }
    const ssize_t size = static_cast<ssize_t>(bytes_read);
#else
#ifdef FPGA_SIM
    ssize_t size = xdma_sim_read(0, (char *)packge, sizeof(FpgaPackgeHead));
#else
    ssize_t size = read(xdma_c2h_fd[0], packge, sizeof(FpgaPackgeHead));
#endif // FPGA_SIM

    if (size < 0) {
      perror("XDMA C2H read failed");
      exit(EXIT_FAILURE);
    }
#endif // U280_DIFFTEST

#ifdef U280_DIFFTEST
    static uint8_t expected_packet_id = 0;
    static bool packet_stream_started = false;
    const uint8_t packet_id = packge->diff_packge[0].packge_idx;
    if (!packet_stream_started && packet_id != 0) {
      fprintf(stderr, "Discarding stale U280 C2H packet: %zd bytes, ID %u; waiting for reset ID 0\n",
              size, static_cast<unsigned>(packet_id));
      continue;
    }
    if (!packet_stream_started) {
      packet_stream_started = true;
      expected_packet_id = 0;
    }
    if (packet_id != expected_packet_id) {
      fprintf(stderr, "U280 C2H packet ID sequence warning: got %u, expected %u; processing payload\n",
              static_cast<unsigned>(packet_id), static_cast<unsigned>(expected_packet_id));
    }
    for (size_t slot = 1; slot < DMA_PACKGE_NUM; slot++) {
      if (packge->diff_packge[slot].packge_idx != 0) {
        fprintf(stderr, "U280 C2H slot alignment mismatch at slot %zu: header byte is %u\n",
                slot, static_cast<unsigned>(packge->diff_packge[slot].packge_idx));
        exit(EXIT_FAILURE);
      }
    }
    if (debug_first_frame) {
      fprintf(stderr, "U280 first C2H frame: %zd bytes, packet ID %u, first 64 bytes:\n", size,
              static_cast<unsigned>(packet_id));
      const auto *raw = reinterpret_cast<const uint8_t *>(packge);
      for (size_t i = 0; i < 64; i++) {
        fprintf(stderr, "%02x%s", raw[i], (i % 16 == 15) ? "\n" : " ");
      }
      const auto *batch = packge->diff_packge[0].diff_packge;
      fprintf(stderr, "U280 first C2H frame nonzero BatchInfo entries (index:id/num):");
      for (size_t i = 0; i < u280_batch_info_entries; i++) {
        const uint8_t num = batch[i * 2];
        const uint8_t id = batch[i * 2 + 1];
        if (num != 0 || id != 0) {
          fprintf(stderr, " %zu:%u/%u", i, static_cast<unsigned>(id), static_cast<unsigned>(num));
        }
      }
      fprintf(stderr, "\n");
      dump_u280_frame_if_requested(packge);
    }
    expected_packet_id = static_cast<uint8_t>(packet_id + 1);
#else
    if (size == 0) {
      fprintf(stderr, "XDMA C2H returned an empty frame\n");
      exit(EXIT_FAILURE);
    }
#endif

    bool valid_frame = true;
#ifdef U280_DIFFTEST
    for (size_t i = 0; i < DMA_PACKGE_NUM; i++) {
      if (!validate_u280_batch(packge->diff_packge[i], i)) {
        valid_frame = false;
      }
    }
    if (!valid_frame) {
      dump_u280_frame_if_requested(packge);
      fprintf(stderr, "Refusing to pass malformed U280 C2H frame to DiffTest DPI\n");
      exit(EXIT_FAILURE);
    }
    if (debug_first_frame) {
      for (size_t slot = 0; slot < DMA_PACKGE_NUM; slot++) {
        const auto *batch = packge->diff_packge[slot].diff_packge;
        size_t data_offset = u280_batch_data_offset;
        for (size_t i = 0; i < u280_batch_info_entries; i++) {
          const uint8_t num = batch[i * 2];
          const uint8_t id = batch[i * 2 + 1];
          const size_t record_size = u280_record_size(id);
          if (record_size == 0) continue;
          for (size_t j = 0; j < num; j++) {
            const auto *record = batch + data_offset + j * record_size;
            const size_t core_offset = record_size - ((id == 1 || id == 2) ? 2 : 1);
            if (id == 5) {
              uint64_t cycle_count = 0;
              uint64_t instr_count = 0;
              uint64_t pc = 0;
              memcpy(&cycle_count, record + 1, sizeof(cycle_count));
              memcpy(&instr_count, record + 9, sizeof(instr_count));
              memcpy(&pc, record + 26, sizeof(pc));
              fprintf(stderr,
                      "U280 TrapEvent: slot=%zu entry=%zu core=%u hasTrap=%u "
                      "hasWFI=%u instr=%" PRIu64 " cycle=%" PRIu64 " pc=0x%016" PRIx64 "\n",
                      slot, i, static_cast<unsigned>(record[core_offset]),
                      static_cast<unsigned>(record[0]), static_cast<unsigned>(record[17]),
                      instr_count, cycle_count, pc);
            } else {
              fprintf(stderr,
                      "U280 frame record: slot=%zu entry=%zu id=%u core=%u data_off=%zu\n",
                      slot, i, static_cast<unsigned>(id),
                      static_cast<unsigned>(record[core_offset]),
                      data_offset + j * record_size);
            }
          }
          data_offset += static_cast<size_t>(num) * record_size;
        }
      }
    }
#endif
    for (size_t i = 0; i < DMA_PACKGE_NUM; i++) {
      if (debug_first_frame) {
        fprintf(stderr, "U280 calling DPI for slot %zu\n", i);
      }
#ifdef U280_DIFFTEST
      process_u280_batch(packge->diff_packge[i]);
#else
      v_difftest_Batch(packge->diff_packge[i].diff_packge);
#endif
      if (debug_first_frame) {
        fprintf(stderr, "U280 DPI returned for slot %zu\n", i);
      }
    }
    debug_first_frame = false;
  }
#ifdef U280_DIFFTEST
  free(read_chunk);
#endif
  free(packge);
}
#endif // USE_THREAD_MEMPOOL

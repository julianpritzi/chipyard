// Test for the CXL memory window (chipyard.example.cxl, CXLRocketConfig).
//
// The window has its own home cache (16 KiB) in front of a 64 KiB memory, and the home has a
// control block (on the CBUS) with a flush register.

#include <stdio.h>
#include <stdint.h>

#define CXL_BASE 0x100000000UL                       // CXLMemParams.base
#define CXL_SIZE (64 * 1024)                         // CXLMemParams.size
#define WORDS    (CXL_SIZE / sizeof(uint64_t))

#define CXL_CTRL     0x2011000UL                     // CXLMemParams.ctrlAddress
#define CTRL_CONFIG  (CXL_CTRL + 0x000)              // read-only: banks, ways, log2(sets), log2(line bytes)
#define CTRL_FLUSH64 (CXL_CTRL + 0x200)              // write an address: that line is written back + dropped

#define CXL_TAP      0x2012000UL                     // CXLMemParams.tapAddress
#define TAP_READS    (CXL_TAP + 0x00)                // Gets that reached the "device"
#define TAP_WRITES   (CXL_TAP + 0x08)                // writes the "device" acknowledged

static inline uint64_t rdcycle(void) {
  uint64_t c;
  asm volatile ("rdcycle %0" : "=r" (c));
  return c;
}

// Wait until all earlier loads and stores have completed
static inline void fence(void) {
  asm volatile ("fence" ::: "memory");
}

// Ask the home to write the line holding `addr` back to memory and drop it from all caches.
// The register only acknowledges the write once the flush is done, so the fence waits for that.
static void flush_line(uint64_t addr) {
  *(volatile uint64_t *) CTRL_FLUSH64 = addr;
  fence();
}

// The tap's counters at one point in time
typedef struct { uint64_t reads, writes; } tap_t;

static tap_t tap_now(void) {
  fence(); // let earlier misses / write-backs finish first, so the counters include them
  tap_t t = { *(volatile uint64_t *) TAP_READS, *(volatile uint64_t *) TAP_WRITES };
  return t;
}

// Print how much the counters went up since *last, then move *last forward
static void tap_report(const char *phase, tap_t *last) {
  tap_t now = tap_now();
  printf("  tap %-24s reads +%lu, writes +%lu\n", phase, now.reads - last->reads, now.writes - last->writes);
  *last = now;
}

// A different value for every word, so a line landing at the wrong address is noticed
static uint64_t pattern(uint64_t i) {
  return 0xC0FFEE0000000000UL ^ (i * 0x9E3779B97F4A7C15UL);
}

int main(void) {
  volatile uint64_t *cxl = (volatile uint64_t *) CXL_BASE;
  volatile uint8_t  *cfg = (volatile uint8_t *) CTRL_CONFIG;

  // 1. Are we talking to our home? Its config register describes its geometry.
  printf("home: %u bank(s), %u ways, %u sets, %u B lines\n",
         cfg[0], cfg[1], 1u << cfg[2], 1u << cfg[3]);

  // 2. One line, timed: read it while it sits in the L1, then flush it and read it again.
  //    The tap reports sit outside the timed parts, so they don't change the cycle counts.
  tap_t tap = tap_now();

  cxl[0] = 42;
  tap_report("a: cxl[0] = 42", &tap);

  uint64_t t0 = rdcycle();
  uint64_t before = cxl[0];
  fence();
  uint64_t t1 = rdcycle();
  tap_report("b: before = cxl[0]", &tap);

  flush_line(CXL_BASE);
  tap_report("c: flush_line", &tap);

  uint64_t t2 = rdcycle();
  uint64_t after = cxl[0];
  fence();
  uint64_t t3 = rdcycle();
  tap_report("d: after = cxl[0]", &tap);

  printf("before flush: %lu (%lu cycles)\n", before, t1 - t0);
  printf("after flush:  %lu (%lu cycles)\n", after, t3 - t2);

  // 3. Fill the whole window: 4x the home's capacity, so most lines must go to the memory
  for (uint64_t i = 0; i < WORDS; i++)
    cxl[i] = pattern(i);
  tap_report("e: fill 64 KiB", &tap);

  // 4. Read it all back and compare
  uint64_t errors = 0;
  for (uint64_t i = 0; i < WORDS; i++) {
    uint64_t got = cxl[i];
    if (got != pattern(i)) {
      if (errors < 5)
        printf("mismatch at %p: got %016lx, expected %016lx\n", &cxl[i], got, pattern(i));
      errors++;
    }
  }
  tap_report("f: read back 64 KiB", &tap);

  printf("CXL window test: %lu words, %lu errors\n", (uint64_t) WORDS, errors);
  return (errors != 0) || (before != 42) || (after != 42);
}

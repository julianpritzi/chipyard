// Two hosts (separate chips) share one coherent memory at 0x1_0000_0000 (TwoHostCXLConfig).
// Both chips run this same program; the chip ID register tells them apart.
#include <riscv-pk/encoding.h>
#include <stdio.h>
#include <stdint.h>

#define CHIP_ID (*(volatile uint32_t *)0x2000)
#define SHARED  ((volatile uint64_t *)0x100000000UL)
#define LINE(n) (SHARED + 8 * (n)) // 8 words per 64-byte line: one variable per line

// Layout of the shared memory (each in its own line, so they don't share a line by accident)
#define READY   LINE(0) // host 0 sets this once it has zeroed everything below
#define COUNT   LINE(1) // barrier: how many hosts arrived
#define ROUND   LINE(2) // barrier: completed barriers
#define PING    LINE(3)
#define PONG    LINE(4)
#define SEQ     LINE(5) // message passing: number of the message in DATA
#define DATA    LINE(6) // 8 words
#define ACK     LINE(7) // message passing: last message host 1 has checked
#define COUNTERS 8      // lines 8.. : counter test

#define MAGIC   0xC0FFEE00C0FFEE00UL
#define HOSTS   2
#define N_COUNT 300
#define N_MSG   50
#define N_PING  50
#define N_LINES 4

static void barrier(void)
{
  __sync_synchronize();
  uint64_t round = *ROUND;
  if (__sync_fetch_and_add(COUNT, 1) == HOSTS - 1) { *COUNT = 0; __sync_synchronize(); *ROUND = round + 1; }
  else while (*ROUND == round) ;
  __sync_synchronize();
}

int main(void)
{
  int id = CHIP_ID;
  int errors = 0;

  // The memory starts with garbage: host 0 clears it, host 1 waits until that's done
  if (id == 0) {
    for (int i = 1; i < 8 * (COUNTERS + N_LINES); i++) SHARED[i] = 0;
    __sync_synchronize();
    *READY = MAGIC;
  } else {
    while (*READY != MAGIC) ;
  }
  barrier();
  printf("host %d: start\n", id);

  // 1. Both hosts update the same lines: a shared counter (atomic) and an own word (plain store)
  uint64_t t0 = rdcycle();
  for (uint64_t i = 1; i <= N_COUNT; i++) {
    volatile uint64_t *line = LINE(COUNTERS + i % N_LINES);
    __sync_fetch_and_add(&line[0], 1);
    line[1 + id] = i;
    if (line[1 + id] != i) errors++;
  }
  uint64_t t1 = rdcycle();
  barrier();
  uint64_t sum = 0;
  for (int l = 0; l < N_LINES; l++) {
    sum += LINE(COUNTERS + l)[0];
    for (int h = 0; h < HOSTS; h++) // the last i each host wrote into this line
      if (LINE(COUNTERS + l)[1 + h] != N_COUNT - (N_COUNT - l) % N_LINES) errors++;
  }
  if (sum != HOSTS * N_COUNT) errors++;
  printf("host %d: counters sum=%lu (expect %d), %lu cycles\n", id, sum, HOSTS * N_COUNT, t1 - t0);

  // 2. Host 0 writes a message, then its number; host 1 must never see a number with old data
  for (uint64_t m = 1; m <= N_MSG; m++) {
    if (id == 0) {
      while (*ACK != m - 1) ;                // host 1 has checked the previous message
      for (int w = 0; w < 8; w++) DATA[w] = m * 100 + w;
      __sync_synchronize();                  // data before number
      *SEQ = m;
    } else {
      while (*SEQ != m) ;
      __sync_synchronize();                  // number before data
      for (int w = 0; w < 8; w++) if (DATA[w] != m * 100 + w) errors++;
      __sync_synchronize();
      *ACK = m;
    }
  }
  barrier();
  printf("host %d: messages done\n", id);

  // 3. Ping-pong: each round trip moves the PING line to host 1 and the PONG line to host 0
  uint64_t p0 = rdcycle();
  for (uint64_t i = 1; i <= N_PING; i++) {
    if (id == 0) { *PING = i; while (*PONG != i) ; }
    else         { while (*PING != i) ; *PONG = i; }
  }
  uint64_t p1 = rdcycle();
  barrier();
  if (id == 0) printf("host 0: ping-pong %lu cycles per round trip\n", (p1 - p0) / N_PING);

  printf("host %d: %s (%d errors)\n", id, errors ? "FAIL" : "PASS", errors);
  return errors ? 1 : 0;
}

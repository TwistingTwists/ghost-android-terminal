// A single process owns all model and Vulkan state. The caller serializes
// requests. On malformed input or device failure it can retry using C++.
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

_Static_assert(sizeof(pthread_t) == sizeof(size_t),
               "pthread_t must match usize");
_Thread_local _Alignas(64) char tls_anchor; // arm64 Bionic TLS alignment
extern void set_model(const void *weights);
extern void pool_init(void);
extern void pool_shutdown(void);
extern float *pcm(void);
extern void *mask(void);
extern uint16_t *result(void);
extern size_t transcribe(size_t samples);
extern void prepare_decoder(void);
extern void gpu_init(int weights_fd);
extern void gpu_close(void);

enum {
  VOCAB = 8193,
  MAX_SAMPLES = 96000,
  MAX_TEXT = 65536,
  MODEL_BYTES = 255253016,
  GPU_BASE = 4800512,
  GPU_END = 236912640,
};
static char pieces[VOCAB][128];
static uint8_t english[VOCAB];
static void *model_map = NULL;

static int is_english(const char *text) {
  if (!strncmp(text, "▁", 3))
    text += 3;
  while (*text) {
    if (*text >= ' ' && *text <= '~')
      text++;
    else if (!strncmp(text, "’", 3))
      text += 3;
    else
      return 0;
  }
  return 1;
}

static void load_model(void) {
  int fd = open("weights.bin", O_RDONLY);
  if (fd < 0)
    exit(1);
  struct stat st;
  if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0 ||
      (size_t)st.st_size != MODEL_BYTES)
    exit(1);
  void *mapped = mmap(NULL, MODEL_BYTES, PROT_READ, MAP_PRIVATE, fd, 0);
  if (mapped == MAP_FAILED)
    exit(1);
  // CPU reads only small scattered norm/bias/dwconv tensors inside the ternary
  // span; disable readahead there so ternary weight pages stay unfaulted.
  (void)madvise((char *)mapped + GPU_BASE, GPU_END - GPU_BASE, MADV_RANDOM);
  model_map = mapped;
  set_model(mapped);

  FILE *tf = fopen("tokens.txt", "r");
  if (!tf)
    exit(1);
  for (int i = 0; i < VOCAB; ++i) {
    char *p = pieces[i];
    if (!fgets(p, sizeof(pieces[i]), tf) || !strchr(p, '\n'))
      exit(1);
    p[strcspn(p, "\r\n")] = 0;
    size_t len = strlen(p);
    if (!len)
      exit(1);
    english[i] = is_english(p);
    if (p[0] == '<' && p[len - 1] == '>')
      p[0] = 0;
    // SentencePiece boundaries become spaces, including within a piece.
    for (char *pos = p; (pos = strstr(pos, "▁")); ++pos) {
      *pos = ' ';
      memmove(pos + 1, pos + 3, strlen(pos + 3) + 1);
    }
  }
  if (fgetc(tf) != EOF || ferror(tf))
    exit(1);
  fclose(tf);
  gpu_init(fd);
  close(fd);
  pool_init();
}

static void reply(size_t count) {
  char text[MAX_TEXT];
  uint32_t length = 0;
  if (count > 750)
    exit(3);
  for (size_t i = 0; i < count; i++) {
    uint16_t id = result()[i];
    if (id >= VOCAB)
      exit(3);
    const char *piece = pieces[id];
    if (!length)
      while (*piece == ' ')
        piece++;
    size_t n = strlen(piece);
    if (n > MAX_TEXT - length)
      exit(3);
    memcpy(text + length, piece, n);
    length += n;
  }
  while (length && text[length - 1] == ' ')
    length--;
  if (fwrite(&length, sizeof length, 1, stdout) != 1 ||
      fwrite(text, 1, length, stdout) != length || fflush(stdout))
    exit(3);
}

int main(void) {
  load_model();
  int previous = -1;
  // Both Android arm64 and the caller use little-endian frames.
  for (;;) {
    uint32_t samples;
    size_t bytes = fread(&samples, 1, sizeof samples, stdin);
    if (!bytes && feof(stdin) && !ferror(stdin))
      break;
    if (bytes != sizeof samples || samples < 320 || samples > MAX_SAMPLES)
      return 2;
    int mode = fgetc(stdin);
    static int16_t input[MAX_SAMPLES];
    if ((mode != 0 && mode != 1) ||
        fread(input, sizeof(*input), samples, stdin) != samples)
      return 2;
    if (mode != previous) {
      if (mode)
        memcpy(mask(), english, VOCAB);
      else
        memset(mask(), 1, VOCAB);
      prepare_decoder();
      previous = mode;
    }
    float *audio = pcm();
    for (size_t i = 0; i < samples; ++i)
      audio[i] = input[i] / 32768.0f;
    reply(transcribe(samples));
  }
  pool_shutdown();
  gpu_close();
  if (model_map) {
    munmap(model_map, MODEL_BYTES);
    model_map = NULL;
  }
  return 0;
}

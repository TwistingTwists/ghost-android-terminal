// A single process owns all model and Vulkan state. The caller serializes
// requests. On malformed input or device failure it can retry using C++.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

_Thread_local _Alignas(64) char tls_anchor; // arm64 Bionic TLS alignment
extern void *model(void);
extern float *pcm(void);
extern void *mask(void);
extern uint16_t *result(void);
extern size_t transcribe(size_t samples);
extern void prepare_decoder(void);
extern void gpu_init(void *weights);
extern void gpu_close(void);

enum { VOCAB = 8193, MAX_SAMPLES = 96000, MAX_TEXT = 65536 };
static char pieces[VOCAB][128];
static uint8_t english[VOCAB];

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
  FILE *wf = fopen("weights.bin", "rb");
  if (!wf || fread(model(), 1, 255253016, wf) != 255253016 ||
      fgetc(wf) != EOF || ferror(wf))
    exit(1);
  fclose(wf);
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
  gpu_init(model());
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
  gpu_close();
  return 0;
}

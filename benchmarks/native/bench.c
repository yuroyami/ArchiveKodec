/*
 * The native reference of docs/speed.md: times one codec at one level on one input with the
 * system's library, single thread, CPU time, the same procedure as the Kotlin harness (warm up,
 * then the best of N samples of repeated calls). Writes the stream it encoded, so the Kotlin
 * side decodes the same bytes.
 *
 *   bench <codec> <level> <input> <stream output> <corpus name> <warmup ms> <sample ms> <samples>
 *
 * Codecs: deflate (zlib, raw), zstd, xz (liblzma, CRC-64), brotli, lz4 (frame; 1 is the fast
 * parser, more is LZ4HC), bzip2, snappy (raw), crc32, adler32 (zlib). Prints one
 * BENCHMARK_RESULT line per operation, as JSON.
 */
#include <bzlib.h>
#include <brotli/decode.h>
#include <brotli/encode.h>
#include <lz4frame.h>
#include <lzma.h>
#include <snappy-c.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <zlib.h>
#include <zstd.h>

static unsigned char *input, *encoded, *decoded;
static size_t input_size, encoded_size, encoded_capacity;
static int level;
static volatile unsigned long sink;

static double cpu_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &t);
    return t.tv_sec * 1e9 + t.tv_nsec;
}

static void fail(const char *what) {
    fprintf(stderr, "bench: %s\n", what);
    exit(1);
}

static size_t deflate_raw(unsigned char *out, size_t capacity) {
    z_stream z;
    memset(&z, 0, sizeof z);
    if (deflateInit2(&z, level, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY) != Z_OK) fail("deflateInit2");
    z.next_in = input; z.avail_in = (uInt) input_size;
    z.next_out = out; z.avail_out = (uInt) capacity;
    if (deflate(&z, Z_FINISH) != Z_STREAM_END) fail("deflate");
    size_t n = z.total_out;
    deflateEnd(&z);
    return n;
}

static void inflate_raw(void) {
    z_stream z;
    memset(&z, 0, sizeof z);
    if (inflateInit2(&z, -15) != Z_OK) fail("inflateInit2");
    z.next_in = encoded; z.avail_in = (uInt) encoded_size;
    z.next_out = decoded; z.avail_out = (uInt) input_size;
    if (inflate(&z, Z_FINISH) != Z_STREAM_END || z.total_out != input_size) fail("inflate");
    inflateEnd(&z);
}

static size_t encode(const char *codec, unsigned char *out, size_t capacity) {
    if (!strcmp(codec, "deflate")) return deflate_raw(out, capacity);
    if (!strcmp(codec, "zstd")) {
        size_t n = ZSTD_compress(out, capacity, input, input_size, level);
        if (ZSTD_isError(n)) fail("ZSTD_compress");
        return n;
    }
    if (!strcmp(codec, "xz")) {
        size_t n = 0;
        if (lzma_easy_buffer_encode((uint32_t) level, LZMA_CHECK_CRC64, NULL, input, input_size, out, &n, capacity) != LZMA_OK) fail("lzma_easy_buffer_encode");
        return n;
    }
    if (!strcmp(codec, "brotli")) {
        size_t n = capacity;
        if (!BrotliEncoderCompress(level, BROTLI_DEFAULT_WINDOW, BROTLI_MODE_GENERIC, input_size, input, &n, out)) fail("BrotliEncoderCompress");
        return n;
    }
    if (!strcmp(codec, "lz4")) {
        LZ4F_preferences_t prefs;
        memset(&prefs, 0, sizeof prefs);
        prefs.compressionLevel = level <= 1 ? 0 : level;
        size_t n = LZ4F_compressFrame(out, capacity, input, input_size, &prefs);
        if (LZ4F_isError(n)) fail("LZ4F_compressFrame");
        return n;
    }
    if (!strcmp(codec, "bzip2")) {
        unsigned int n = (unsigned int) capacity;
        if (BZ2_bzBuffToBuffCompress((char *) out, &n, (char *) input, (unsigned int) input_size, level, 0, 0) != BZ_OK) fail("BZ2_bzBuffToBuffCompress");
        return n;
    }
    if (!strcmp(codec, "snappy")) {
        size_t n = capacity;
        if (snappy_compress((const char *) input, input_size, (char *) out, &n) != SNAPPY_OK) fail("snappy_compress");
        return n;
    }
    fail("unknown codec");
    return 0;
}

static void decode(const char *codec) {
    if (!strcmp(codec, "deflate")) { inflate_raw(); return; }
    if (!strcmp(codec, "zstd")) {
        size_t n = ZSTD_decompress(decoded, input_size, encoded, encoded_size);
        if (ZSTD_isError(n) || n != input_size) fail("ZSTD_decompress");
        return;
    }
    if (!strcmp(codec, "xz")) {
        uint64_t memlimit = UINT64_MAX;
        size_t in = 0, out = 0;
        if (lzma_stream_buffer_decode(&memlimit, 0, NULL, encoded, &in, encoded_size, decoded, &out, input_size) != LZMA_OK || out != input_size) fail("lzma_stream_buffer_decode");
        return;
    }
    if (!strcmp(codec, "brotli")) {
        size_t n = input_size;
        if (BrotliDecoderDecompress(encoded_size, encoded, &n, decoded) != BROTLI_DECODER_RESULT_SUCCESS || n != input_size) fail("BrotliDecoderDecompress");
        return;
    }
    if (!strcmp(codec, "lz4")) {
        LZ4F_dctx *context;
        if (LZ4F_isError(LZ4F_createDecompressionContext(&context, LZ4F_VERSION))) fail("LZ4F_createDecompressionContext");
        size_t out = input_size, in = encoded_size;
        size_t rest = LZ4F_decompress(context, decoded, &out, encoded, &in, NULL);
        if (LZ4F_isError(rest) || rest != 0 || out != input_size) fail("LZ4F_decompress");
        LZ4F_freeDecompressionContext(context);
        return;
    }
    if (!strcmp(codec, "bzip2")) {
        unsigned int n = (unsigned int) input_size;
        if (BZ2_bzBuffToBuffDecompress((char *) decoded, &n, (char *) encoded, (unsigned int) encoded_size, 0, 0) != BZ_OK || n != input_size) fail("BZ2_bzBuffToBuffDecompress");
        return;
    }
    if (!strcmp(codec, "snappy")) {
        size_t n = input_size;
        if (snappy_uncompress((const char *) encoded, encoded_size, (char *) decoded, &n) != SNAPPY_OK || n != input_size) fail("snappy_uncompress");
        return;
    }
    fail("unknown codec");
}

typedef void (*operation)(const char *);
static const char *operation_codec;
static void encode_once(const char *codec) { sink += encode(codec, encoded, encoded_capacity); }
static void checksum_once(const char *codec) {
    if (!strcmp(codec, "crc32")) sink += crc32(0, input, (uInt) input_size);
    else sink += adler32(1, input, (uInt) input_size);
}

/* Warm up for warmup_ns of CPU time, then take `samples` samples of at least sample_ns each; the best per-call time. */
static double best_ns(operation run, const char *codec, double warmup_ns, double sample_ns, int samples) {
    double start = cpu_ns();
    long calls = 0;
    while (cpu_ns() - start < warmup_ns || calls < 3) { run(codec); calls++; }
    double best = 1e300;
    for (int s = 0; s < samples; s++) {
        long iterations = 0;
        double begin = cpu_ns(), elapsed;
        do { run(codec); iterations++; elapsed = cpu_ns() - begin; } while (elapsed < sample_ns);
        double per_call = elapsed / iterations;
        if (per_call < best) best = per_call;
    }
    return best;
}

static void report(const char *operation_name, const char *corpus, double ns, size_t output_bytes) {
    printf("BENCHMARK_RESULT {\"suite\":\"speed\",\"platform\":\"native\",\"operation\":\"%s\",\"corpus\":\"%s\","
           "\"bytes\":%zu,\"output_bytes\":%zu,\"cpu_ns_per_call\":%.1f,\"mb_per_second\":%.3f}\n",
           operation_name, corpus, input_size, output_bytes, ns, input_size * 1000.0 / ns);
}

int main(int argc, char **argv) {
    if (argc != 9) fail("usage: bench <codec> <level> <input> <stream output> <corpus> <warmup ms> <sample ms> <samples>");
    const char *codec = argv[1];
    level = atoi(argv[2]);
    double warmup_ns = atof(argv[6]) * 1e6, sample_ns = atof(argv[7]) * 1e6;
    int samples = atoi(argv[8]);
    FILE *file = fopen(argv[3], "rb");
    if (!file) fail("cannot open the input");
    fseek(file, 0, SEEK_END);
    input_size = (size_t) ftell(file);
    fseek(file, 0, SEEK_SET);
    input = malloc(input_size + 1);
    if (fread(input, 1, input_size, file) != input_size) fail("short read");
    fclose(file);
    char name[64];
    if (!strcmp(codec, "crc32") || !strcmp(codec, "adler32")) {
        report(codec, argv[5], best_ns(checksum_once, codec, warmup_ns, sample_ns, samples), 0);
        return 0;
    }
    encoded_capacity = input_size + input_size / 2 + (1 << 20);
    encoded = malloc(encoded_capacity);
    decoded = malloc(input_size + 1);
    encoded_size = encode(codec, encoded, encoded_capacity);
    decode(codec);
    if (memcmp(decoded, input, input_size)) fail("round trip differs");
    FILE *out = fopen(argv[4], "wb");
    if (!out || fwrite(encoded, 1, encoded_size, out) != encoded_size) fail("cannot write the stream");
    fclose(out);
    operation_codec = codec;
    snprintf(name, sizeof name, "%s.encode.%d", codec, level);
    double encode_ns = best_ns(encode_once, codec, warmup_ns, sample_ns, samples);
    report(name, argv[5], encode_ns, encoded_size);
    snprintf(name, sizeof name, "%s.decode.%d", codec, level);
    report(name, argv[5], best_ns(decode, codec, warmup_ns, sample_ns, samples), input_size);
    return 0;
}

/* TamaDroid: HAL + JNI-обёртка над оригинальной TamaLIB. Ядро не изменяется. */
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <android/log.h>

#include "tamalib.h"
#include "cpu.h"
#include "hw.h"
#include "hal.h"

#define ROM_WORDS 6144
#define ROM_BYTES (ROM_WORDS * 2)
#define LW 32
#define LH 16
#define NICONS 8
#define RAM_N 0x280
#ifndef INT_SLOT_NUM
#define INT_SLOT_NUM 6
#endif

#ifdef GET_MEMORY
#define MGET(s, n) GET_MEMORY((s)->memory, (n))
#define MSET(s, n, v) SET_MEMORY((s)->memory, (n), (v))
#else
#define MGET(s, n) ((s)->memory[(n)])
#define MSET(s, n, v) ((s)->memory[(n)] = (v))
#endif

static pthread_mutex_t mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_t thr;
static volatile int thr_run, waiters;

static u12_t rom_orig[ROM_WORDS], rom[ROM_WORDS];
static int rom_loaded, inited;
static volatile int paused, powered = 1;
static uint8_t lcd[LH][LW], icons[NICONS];
static volatile uint32_t snd_freq;
static volatile int snd_on;
static double speed = 1.0;
static int64_t base_real, base_virt;
static int64_t glitch_until;
static int glitch_p;
static uint32_t rs = 0x9E3779B9u;

static uint32_t rnd(void) { rs ^= rs << 13; rs ^= rs >> 17; rs ^= rs << 5; return rs; }
static int64_t now_us(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000 + t.tv_nsec / 1000;
}
/* Виртуальные часы: дробная скорость и пауза без «догоняния» */
static int64_t vnow(void) {
    if (paused || !powered) return base_virt;
    return base_virt + (int64_t)((double)(now_us() - base_real) * speed);
}
static void clock_set(int p, int pw, double sp) {
    int64_t v = vnow();
    paused = p; powered = pw; speed = sp;
    base_real = now_us(); base_virt = v;
}
static void lock_ui(void) {
    __sync_fetch_and_add(&waiters, 1);
    pthread_mutex_lock(&mtx);
    __sync_fetch_and_sub(&waiters, 1);
}
static void unlock_ui(void) { pthread_mutex_unlock(&mtx); }

static int valid_addr(int a) {
    return (a >= 0 && a < RAM_N) || (a >= 0xE00 && a < 0xE50) ||
           (a >= 0xE80 && a < 0xED0) || (a >= 0xF00 && a < 0xF80);
}
static u4_t mget(int a) { state_t *s = cpu_get_state(); return (u4_t)(MGET(s, a) & 0xF); }
static void mset(int a, u4_t v) { state_t *s = cpu_get_state(); MSET(s, a, (v & 0xF)); }

/* ---------- HAL ---------- */
static void *h_malloc(u32_t n) { return malloc(n); }
static void h_free(void *p) { free(p); }
static void h_halt(void) {}
static bool_t h_log_en(log_level_t l) { return l == LOG_ERROR; }
static void h_log(log_level_t l, char *f, ...) {
    va_list a; va_start(a, f); __android_log_vprint(ANDROID_LOG_WARN, "TamaLIB", f, a); va_end(a);
}
static timestamp_t h_ts(void) { return (timestamp_t)vnow(); }
static void h_sleep(timestamp_t ts) {
    int32_t d = (int32_t)(ts - (timestamp_t)vnow());
    if (d < -50000) { base_virt += d; return; }   /* сильно отстали — не догоняем рывком */
    if (d > 1000) {
        int64_t r = (int64_t)(d / speed);
        if (r > 20000) r = 20000;
        struct timespec t = { (time_t)(r / 1000000), (long)(r % 1000000) * 1000 };
        pthread_mutex_unlock(&mtx);
        nanosleep(&t, NULL);
        pthread_mutex_lock(&mtx);
    }
}
static void h_update(void) {}
static void h_matrix(u8_t x, u8_t y, bool_t v) { if (x < LW && y < LH) lcd[y][x] = v ? 1 : 0; }
static void h_icon(u8_t i, bool_t v) { if (i < NICONS) icons[i] = v ? 1 : 0; }
static void h_freq(u32_t f) { snd_freq = f; }
static void h_play(bool_t en) { snd_on = en; }
static int h_handler(void) { return 0; }

static hal_t hal = {
    .malloc = &h_malloc, .free = &h_free, .halt = &h_halt,
    .is_log_enabled = &h_log_en, .log = &h_log,
    .sleep_until = &h_sleep, .get_timestamp = &h_ts,
    .update_screen = &h_update, .set_lcd_matrix = &h_matrix, .set_lcd_icon = &h_icon,
    .set_frequency = &h_freq, .play_frequency = &h_play, .handler = &h_handler,
};

static int do_init(void) {
    if (inited) { tamalib_release(); inited = 0; }
    memset(lcd, 0, sizeof lcd); memset(icons, 0, sizeof icons); snd_on = 0;
    tamalib_register_hal(&hal);
    clock_set(paused, powered, speed);
    if (tamalib_init(rom, NULL, 1000000)) return -1;
    tamalib_set_exec_mode(EXEC_MODE_RUN);
    inited = 1;
    return 0;
}

static void apply_glitch(void) {
    if (glitch_p && (rnd() % 20000) < (uint32_t)glitch_p) {
        if (now_us() > glitch_until) { glitch_p = 0; return; }
        int a = rnd() % RAM_N; mset(a, mget(a) ^ (1u << (rnd() % 4)));
    }
}

static void *loop(void *arg) {
    unsigned n = 0;
    pthread_mutex_lock(&mtx);
    while (thr_run) {
        if (!inited || paused || !powered) {
            pthread_mutex_unlock(&mtx); usleep(16000); pthread_mutex_lock(&mtx); continue;
        }
        apply_glitch();
        tamalib_step();
        if ((++n & 63) == 0 && waiters) {
            pthread_mutex_unlock(&mtx);
            for (int i = 0; i < 100 && waiters; i++) sched_yield();
            pthread_mutex_lock(&mtx);
        }
    }
    pthread_mutex_unlock(&mtx);
    return NULL;
}

/* ---------- Сохранения ---------- */
#define FIELDS(X) X(pc) X(x) X(y) X(a) X(b) X(np) X(sp) X(flags) X(tick_counter) \
    X(clk_timer_timestamp) X(prog_timer_timestamp) X(prog_timer_enabled) X(prog_timer_data) X(prog_timer_rld)

static int state_size(void) {
    state_t *s = cpu_get_state(); int n = 4;
#define SZ(f) n += sizeof(*s->f);
    FIELDS(SZ)
    n += sizeof(interrupt_t) * INT_SLOT_NUM;
    for (int a = 0; a < 0x1000; a++) if (valid_addr(a)) n++;
    return n;
}
static int state_save(uint8_t *b) {
    state_t *s = cpu_get_state(); int p = 4; memcpy(b, "TDS1", 4);
#define WR(f) memcpy(b + p, s->f, sizeof(*s->f)); p += sizeof(*s->f);
    FIELDS(WR)
    memcpy(b + p, s->interrupts, sizeof(interrupt_t) * INT_SLOT_NUM); p += sizeof(interrupt_t) * INT_SLOT_NUM;
    for (int a = 0; a < 0x1000; a++) if (valid_addr(a)) b[p++] = mget(a);
    return p;
}
static void state_load(const uint8_t *b) {
    state_t *s = cpu_get_state(); int p = 4;
#define RD(f) memcpy(s->f, b + p, sizeof(*s->f)); p += sizeof(*s->f);
    FIELDS(RD)
    memcpy(s->interrupts, b + p, sizeof(interrupt_t) * INT_SLOT_NUM); p += sizeof(interrupt_t) * INT_SLOT_NUM;
    for (int a = 0; a < 0x1000; a++) if (valid_addr(a)) mset(a, b[p++]);
    cpu_refresh_hw();
}

/* ---------- JNI ---------- */
#define FN(r, n) JNIEXPORT r JNICALL Java_com_tamadroid_Native_##n

FN(void, start)(JNIEnv *e, jobject o) {
    if (thr_run) return;
    rs ^= (uint32_t)now_us(); thr_run = 1;
    pthread_create(&thr, NULL, loop, NULL);
}

FN(jboolean, loadRom)(JNIEnv *e, jobject o, jbyteArray d) {
    if ((*e)->GetArrayLength(e, d) < ROM_BYTES) return JNI_FALSE;
    jbyte *b = (*e)->GetByteArrayElements(e, d, NULL);
    lock_ui();
    for (int i = 0; i < ROM_WORDS; i++)
        rom_orig[i] = (u12_t)((((uint8_t)b[i * 2] & 0xF) << 8) | (uint8_t)b[i * 2 + 1]);
    memcpy(rom, rom_orig, sizeof rom);
    rom_loaded = 1;
    int r = do_init();
    unlock_ui();
    (*e)->ReleaseByteArrayElements(e, d, b, JNI_ABORT);
    return r == 0;
}

FN(void, coldStart)(JNIEnv *e, jobject o) {
    lock_ui();
    if (rom_loaded) { memcpy(rom, rom_orig, sizeof rom); do_init(); }
    unlock_ui();
}

FN(void, reset)(JNIEnv *e, jobject o) {
    static u4_t bak[RAM_N];
    lock_ui();
    if (inited) {
        for (int a = 0; a < RAM_N; a++) bak[a] = mget(a);
        do_init();
        for (int a = 0; a < RAM_N; a++) mset(a, bak[a]);
        cpu_refresh_hw();
    }
    unlock_ui();
}

FN(void, setPower)(JNIEnv *e, jobject o, jboolean on) { lock_ui(); clock_set(paused, on, speed); if (!on) snd_on = 0; unlock_ui(); }
FN(void, setPaused)(JNIEnv *e, jobject o, jboolean p) { lock_ui(); clock_set(p, powered, speed); unlock_ui(); }
FN(void, setSpeed)(JNIEnv *e, jobject o, jfloat s) {
    if (s < 0.1f) s = 0.1f;
    if (s > 16.f) s = 16.f;
    lock_ui(); clock_set(paused, powered, s); unlock_ui();
}

FN(void, button)(JNIEnv *e, jobject o, jint id, jboolean pressed) {
    lock_ui();
    if (inited && id >= 0 && id < 3) tamalib_set_button((button_t)id, (btn_state_t)(pressed ? 1 : 0));
    unlock_ui();
}

FN(jboolean, frame)(JNIEnv *e, jobject o, jbyteArray out) {
    uint8_t buf[LW * LH + NICONS];
    lock_ui();
    int ok = inited && powered;
    if (ok) { memcpy(buf, lcd, LW * LH); memcpy(buf + LW * LH, icons, NICONS); }
    unlock_ui();
    if (ok) (*e)->SetByteArrayRegion(e, out, 0, sizeof buf, (jbyte *)buf);
    return ok;
}

/* Сырой LCD 40×16 прямо из видеопамяти 0xE00/0xE80 */
FN(jboolean, rawLcd)(JNIEnv *e, jobject o, jbyteArray out) {
    uint8_t buf[40 * 16];
    lock_ui();
    int ok = inited && powered;
    if (ok) for (int r = 0; r < 2; r++) for (int c = 0; c < 40; c++) {
        int base = r ? 0xE80 : 0xE00;
        int v = mget(base + c * 2) | (mget(base + c * 2 + 1) << 4);
        for (int bit = 0; bit < 8; bit++) buf[(r * 8 + bit) * 40 + c] = (v >> bit) & 1;
    }
    unlock_ui();
    if (ok) (*e)->SetByteArrayRegion(e, out, 0, sizeof buf, (jbyte *)buf);
    return ok;
}

FN(jint, pc)(JNIEnv *e, jobject o) {
    lock_ui(); int v = inited ? *cpu_get_state()->pc : 0; unlock_ui(); return v;
}
FN(jint, soundFreq)(JNIEnv *e, jobject o) { return (inited && powered && !paused && snd_on) ? (jint)snd_freq : 0; }

FN(void, shock)(JNIEnv *e, jobject o, jint kind, jint st) {
    lock_ui();
    if (!inited) { unlock_ui(); return; }
    state_t *s = cpu_get_state();
    int all = kind == 6;
    if (kind == 0 || all) for (int i = 0, n = 1 + st / 5; i < n; i++) {
        int a = rnd() % RAM_N; mset(a, mget(a) ^ (1u << (rnd() % 4)));
    }
    if (kind == 1 || all) {
        for (int i = 0, n = 4 + st; i < n; i++) {
            int a = (rnd() & 1 ? 0xE80 : 0xE00) + rnd() % 0x50; mset(a, rnd() & 0xF);
        }
        cpu_refresh_hw();
    }
    if (kind == 2 || all) {
        *s->a = rnd() & 0xF;
        if ((int)(rnd() % 100) < st) *s->b = rnd() & 0xF;
        if ((int)(rnd() % 100) < st) *s->x = rnd() & 0xFFF;
        if ((int)(rnd() % 100) < st) *s->y = rnd() & 0xFFF;
        if ((int)(rnd() % 100) < st) *s->flags = rnd() & 0xF;
    }
    if (kind == 3 || all) { *s->pc = rnd() % ROM_WORDS; *s->np = (*s->pc >> 8) & 0x1F; }
    if (kind == 4 || all) {
        int len = 4 + st * 2, from = rnd() % (RAM_N - len);
        for (int a = from; a < from + len; a++) mset(a, 0);
    }
    if (kind == 5 || all) { glitch_until = now_us() + (500 + st * 50) * 1000LL; glitch_p = st < 1 ? 1 : st; }
    unlock_ui();
}

FN(jint, romRead)(JNIEnv *e, jobject o, jint a) { return (rom_loaded && a >= 0 && a < ROM_WORDS) ? rom[a] : -1; }
FN(jboolean, romWrite)(JNIEnv *e, jobject o, jint a, jint w) {
    if (!rom_loaded || a < 0 || a >= ROM_WORDS) return JNI_FALSE;
    lock_ui(); rom[a] = (u12_t)(w & 0xFFF); unlock_ui();
    return JNI_TRUE;
}
FN(jint, peek)(JNIEnv *e, jobject o, jint a) {
    if (!valid_addr(a)) return -1;
    lock_ui(); int v = inited ? mget(a) : -1; unlock_ui(); return v;
}
FN(jboolean, poke)(JNIEnv *e, jobject o, jint a, jint v) {
    if (!valid_addr(a)) return JNI_FALSE;
    lock_ui();
    int ok = inited;
    if (ok) { mset(a, (u4_t)v); if (a >= 0xE00) cpu_refresh_hw(); }
    unlock_ui();
    return ok;
}

FN(jbyteArray, saveState)(JNIEnv *e, jobject o) {
    static uint8_t buf[8192];
    lock_ui();
    int n = inited ? state_save(buf) : 0;
    unlock_ui();
    if (!n) return NULL;
    jbyteArray r = (*e)->NewByteArray(e, n);
    (*e)->SetByteArrayRegion(e, r, 0, n, (jbyte *)buf);
    return r;
}
FN(jboolean, loadState)(JNIEnv *e, jobject o, jbyteArray d) {
    int len = (*e)->GetArrayLength(e, d), ok = 0;
    jbyte *b = (*e)->GetByteArrayElements(e, d, NULL);
    lock_ui();
    if (inited && len == state_size() && memcmp(b, "TDS1", 4) == 0) { state_load((uint8_t *)b); ok = 1; }
    unlock_ui();
    (*e)->ReleaseByteArrayElements(e, d, b, JNI_ABORT);
    return ok;
}

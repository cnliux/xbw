/*
 * xbw_core.c — libretro 宿主核心（自研，参考 Lemuroid/libretro-droid 结构，未复制其代码）。
 *
 * 设计：
 *  - dlopen("libfceumm.so")（核心名由调用方给）→ dlsym retro_*；
 *    核心之间互不依赖，加新核心 = 新增一个 .so 模块；
 *  - 视频：核心 retro_run() 回调 video_refresh → 最近邻缩放 + 黑边居中
 *    直接写 ANativeWindow（纯软件渲染，无 GL 依赖，Mali-450 老盒子也能跑）；
 *  - 音频：audio 回调 → SPSC 环形缓冲 → 仿真线程写入 Java AudioTrack
 *    （WRITE_BLOCKING，背压天然给主循环限速）；
 *  - 输入：Java 侧手柄事件推进原子位图，retro_input_state 直接读位；
 *  - 存档：retro_serialize/unserialize 暴露成字节数组；
 *    SRAM（电池存档）落 <rom>.sram 文件，启动时自动吃回。
 * 【修改】支持最多 4 玩家 port0..3；FC 自动开四分数码器，SNES 开 4 人分线器。
 */
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "libretro.h"

#define TAG "XbwCore"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* ── 核心导出函数指针 ──────────────────────────────────────────── */
static struct {
    void *handle;
    unsigned (*api_version)(void);
    void (*init)(void);
    void (*deinit)(void);
    void (*get_system_info)(struct retro_system_info *);
    void (*get_av_info)(struct retro_system_av_info *);
    bool (*set_environment)(retro_environment_t);
    void (*set_video_refresh)(retro_video_refresh_t);
    void (*set_input_poll)(retro_input_poll_t);
    void (*set_input_state)(retro_input_state_t);
    void (*set_audio_sample)(retro_audio_sample_t);
    void (*set_audio_sample_batch)(retro_audio_sample_batch_t);
    void (*set_controller_port_device)(unsigned, unsigned);
    bool (*load_game)(const struct retro_game_info *);
    void (*unload_game)(void);
    void (*run)(void);
    void (*reset)(void);
    size_t (*serialize_size)(void);
    bool (*serialize)(void *, size_t);
    bool (*unserialize)(const void *, size_t);
    void *(*get_memory_data)(int);
    size_t (*get_memory_size)(int);
    /* 金手指：可选符号（fbneo 里是空实现，某些核心干脆不导出） */
    void (*cheat_reset)(void);
    void (*cheat_set)(unsigned, bool, const char *);
} core;

#define LOAD_SYM(field, name)                                          \
    do {                                                               \
        core.field = (void *)dlsym(core.handle, name);                 \
        if (!core.field) { LOGE("dlsym %s failed", name); return 0; }  \
    } while (0)

static int resolve_core_symbols(void) {
    LOAD_SYM(api_version, "retro_api_version");
    LOAD_SYM(init, "retro_init");
    LOAD_SYM(deinit, "retro_deinit");
    LOAD_SYM(get_system_info, "retro_get_system_info");
    LOAD_SYM(get_av_info, "retro_get_system_av_info");
    LOAD_SYM(set_environment, "retro_set_environment");
    LOAD_SYM(set_video_refresh, "retro_set_video_refresh");
    LOAD_SYM(set_input_poll, "retro_set_input_poll");
    LOAD_SYM(set_input_state, "retro_set_input_state");
    LOAD_SYM(set_audio_sample, "retro_set_audio_sample");
    LOAD_SYM(set_audio_sample_batch, "retro_set_audio_sample_batch");
    LOAD_SYM(set_controller_port_device, "retro_set_controller_port_device");
    LOAD_SYM(load_game, "retro_load_game");
    LOAD_SYM(unload_game, "retro_unload_game");
    LOAD_SYM(run, "retro_run");
    LOAD_SYM(reset, "retro_reset");
    LOAD_SYM(serialize_size, "retro_serialize_size");
    LOAD_SYM(serialize, "retro_serialize");
    LOAD_SYM(unserialize, "retro_unserialize");
    LOAD_SYM(get_memory_data, "retro_get_memory_data");
    LOAD_SYM(get_memory_size, "retro_get_memory_size");
    /* 金手指是可选能力：不能用 LOAD_SYM（缺失会直接 return 0 让核心加载失败） */
    core.cheat_reset = (void *)dlsym(core.handle, "retro_cheat_reset");
    core.cheat_set = (void *)dlsym(core.handle, "retro_cheat_set");
    if (!core.cheat_reset || !core.cheat_set)
        LOGI("core has no cheat support (reset=%p set=%p)", (void *)core.cheat_reset, (void *)core.cheat_set);
    return 1;
}

/* ── 全局会话状态 ──────────────────────────────────────────────── */
static JavaVM *g_jvm;
static char g_system_dir[1024];
static char g_core_lib[1024];        /* 记住核心 .so 路径：换 ROM 兜底时要重新 dlopen */
static char g_rom_path[1024];
static void *g_rom_data_keep;         /* 内存加载时核心可能长期持有该指针 */
static int g_core_inited;             /* retro_init 是否已调用：失败回滚时避免误调 deinit */
static pthread_t g_emu_thread;
static pthread_t g_render_thread;
static int g_emu_started;
static int g_render_started;

/* 会话生命周期锁：loadCore / 换 ROM 兜底 / stop / 存档读档 串行化。
 * onDestroy 在独立线程 stop，快速退出再进新游戏时不能和下一次 loadCore 并发。 */
static pthread_mutex_t g_session_lock = PTHREAD_MUTEX_INITIALIZER;

/* 跨线程计数器用 acquire/release，避免 volatile 在 AArch64 上的数据竞争 */
#define ATOMIC_LOAD(x)  __atomic_load_n(&(x), __ATOMIC_ACQUIRE)
#define ATOMIC_STORE(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELEASE)

static volatile int g_running;
static volatile int g_paused;
static volatile int g_reset_request;

/* 输入位图：bit = RETRO_DEVICE_ID_JOYPAD_*（UI 线程写、仿真线程读），最多 4 玩家。
 * 注意：bit 12/13 是 L2/R2，14/15 才是 L3/R3（见 libretro.h）。 */
#define MAX_PLAYERS 4
static volatile int32_t g_input_bits[MAX_PLAYERS] = {0};

/* 金手指队列：UI 线程整表替换、仿真线程应用。
 * ⚠️ retro_cheat_set 会改核心内部的读处理器（FCEUmm: FCEUI_AddCheat），
 * 必须在仿真线程调用；UI 线程直调会和 retro_run 抢同一份状态。 */
static pthread_mutex_t g_cheat_lock = PTHREAD_MUTEX_INITIALIZER;
static char **g_cheat_codes;          /* 每条已展开的 libretro 码，strdup 持有 */
static int g_cheat_count;
static volatile int g_cheat_dirty;

/* ── 即时存档/读档请求队列 ────────────────────────────────────────
 * retro_serialize / retro_unserialize 会遍历或重建核心内部状态，
 * 必须和 retro_run 串行：UI 线程直接调用会和仿真线程抢同一份状态
 * （实测表现为存档偶发损坏、读档后画面卡死或崩溃）。
 * 这里把请求投给仿真线程执行，调用线程持锁等待；2 秒内没人接手就撤回
 * （此时仿真线程还没开始处理，缓冲区仍由调用方释放，不会 UAF）。 */
static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_state_cond = PTHREAD_COND_INITIALIZER;
static volatile int g_state_req;     /* 0=空闲 1=存档 2=读档 */
static int g_state_done;
static int g_state_ok;
static void *g_state_out;            /* 存档输出缓冲：请求期间归仿真线程写 */
static size_t g_state_out_cap;
static const void *g_state_in;       /* 读档输入缓冲：调用方在等待期间保持有效 */
static size_t g_state_in_len;

/* ── core options（街机金手指走这条管线）──────────────────────────
 * FBNeo 的金手指不是 retro_cheat_set（它是空函数），而是把 cheat ini
 * 转成 core options 下发（key=fbneo-cheat-N-<drv>-<名称>），前端保存
 * 当前取值、核心在 retro_run 里 GET_VARIABLE_UPDATE 后重读并打补丁。
 * 这里只捕获 fbneo-cheat- 前缀的选项；DIP/IPS/系统项一律不存，
 * GET_VARIABLE 答不上来核心就用默认值 —— 其他核心零行为变化。 */
#define OPT_MAX 256
typedef struct {
    char *key;            /* fbneo-cheat-N-<drv>-<名称> */
    char *desc;           /* [Cheat][<ini文件>] <名称>，直接给 UI 显示 */
    char **values;        /* "N - 选项名" */
    int n_values;
    int current;
    int def_idx;
} core_option;
static core_option g_opts[OPT_MAX];
static int g_opt_count;
static pthread_mutex_t g_opt_lock = PTHREAD_MUTEX_INITIALIZER;
static volatile int g_opt_dirty;

static const char OPT_PREFIX[] = "fbneo-cheat-";

static void clear_options_locked(void) {
    for (int i = 0; i < g_opt_count; i++) {
        free(g_opts[i].key);
        free(g_opts[i].desc);
        for (int j = 0; j < g_opts[i].n_values; j++) free(g_opts[i].values[j]);
        free(g_opts[i].values);
    }
    g_opt_count = 0;
    g_opt_dirty = 0;
}

/* vals 为 v1/v2 definition 通用的 values 数组（元素布局相同） */
static void opt_add_locked(const char *key, const char *desc, const char *def,
                           const struct retro_core_option_value *vals) {
    if (!key || strncmp(key, OPT_PREFIX, sizeof(OPT_PREFIX) - 1) != 0) return;
    if (g_opt_count >= OPT_MAX) return;
    int n = 0;
    while (n < RETRO_NUM_CORE_OPTION_VALUES_MAX && vals[n].value) n++;
    if (n <= 0) return;
    core_option *o = &g_opts[g_opt_count];
    o->key = strdup(key);
    o->desc = strdup(desc && desc[0] ? desc : key);
    o->values = calloc((size_t)n, sizeof(char *));
    if (!o->key || !o->desc || !o->values) {
        free(o->key); free(o->desc); free(o->values);
        o->key = o->desc = NULL; o->values = NULL;
        return;
    }
    for (int i = 0; i < n; i++) {
        o->values[i] = strdup(vals[i].value);
        if (!o->values[i]) {
            /* 任一 value 分配失败就整项回滚，避免后续 strlen(NULL) 崩溃 */
            for (int j = 0; j < i; j++) free(o->values[j]);
            free(o->values); free(o->key); free(o->desc);
            o->key = o->desc = NULL; o->values = NULL; o->n_values = 0;
            return;
        }
    }
    o->n_values = n;
    o->current = o->def_idx = 0;
    for (int i = 0; i < n; i++) {
        if (def && strcmp(o->values[i], def) == 0) { o->def_idx = i; break; }
    }
    o->current = o->def_idx;
    g_opt_count++;
}

static core_option *find_opt_locked(const char *key) {
    for (int i = 0; i < g_opt_count; i++) {
        if (strcmp(g_opts[i].key, key) == 0) return &g_opts[i];
    }
    return NULL;
}

/* 视频 surface：UI 线程替换，锁保护仿真线程使用 */
static pthread_mutex_t g_surf_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_window;       /* 已 retain */
static uint32_t g_buf_format;         /* SET_PIXEL_FORMAT 协商结果 */
static unsigned g_win_req_w, g_win_req_h;
static int g_win_req_fmt;

/* AV 信息（load_game 成功后有效） */
static unsigned g_base_w, g_base_h;
static float g_aspect;
static double g_fps, g_sample_rate;

/* 音频 SPSC 环 */
#define AUDIO_RING_SAMPLES (128 * 1024)   /* int16 个数（交织立体声） */
static int16_t *g_audio_ring;
static volatile size_t g_audio_head, g_audio_tail;
static jobject g_audio_track;             /* GlobalRef */
static jmethodID g_write_mid;
static jshortArray g_audio_jbuf;          /* GlobalRef 复用拷贝缓冲 */

static void ring_write(const int16_t *src, size_t n) {
    if (!g_audio_ring) return;
    size_t head = ATOMIC_LOAD(g_audio_head);
    const size_t tail = ATOMIC_LOAD(g_audio_tail);
    for (size_t i = 0; i < n; i++) {
        size_t nh = (head + 1) % AUDIO_RING_SAMPLES;
        if (nh == tail) break;    /* 满了丢样本：宁可偶发爆音不死锁 */
        g_audio_ring[head] = src[i];
        head = nh;
    }
    ATOMIC_STORE(g_audio_head, head);   /* release：样本写完才让消费者看见 */
}

static size_t ring_read(int16_t *dst, size_t max) {
    if (!g_audio_ring) return 0;
    size_t got = 0;
    size_t tail = ATOMIC_LOAD(g_audio_tail);
    const size_t head = ATOMIC_LOAD(g_audio_head);
    while (got < max && tail != head) {
        dst[got++] = g_audio_ring[tail];
        tail = (tail + 1) % AUDIO_RING_SAMPLES;
    }
    ATOMIC_STORE(g_audio_tail, tail);
    return got;
}

/* ── libretro 回调实现 ─────────────────────────────────────────── */

static int64_t now_ns(void);

static bool cb_environment(unsigned cmd, void *data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            enum retro_pixel_format *f = (enum retro_pixel_format *)data;
            if (*f == RETRO_PIXEL_FORMAT_XRGB8888 || *f == RETRO_PIXEL_FORMAT_RGB565) {
                g_buf_format = (uint32_t)*f;
                return true;
            }
            return false;   /* 1555 不支持：核心会退回 8888/565 */
        }
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: {
            const char **out = (const char **)data;
            *out = g_system_dir;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            struct retro_variable *var = (struct retro_variable *)data;
            if (!var || !var->key) return false;
            pthread_mutex_lock(&g_opt_lock);
            core_option *o = find_opt_locked(var->key);
            const char *val = (o && o->current >= 0 && o->current < o->n_values)
                                  ? o->values[o->current] : NULL;
            pthread_mutex_unlock(&g_opt_lock);
            if (!val) return false;   /* 未捕获的选项（DIP/IPS/系统项）→ 核心走默认 */
            var->value = val;         /* 指向存储中的稳定串；核心只在本调用窗口内读 */
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: {
            bool *b = (bool *)data;
            *b = (g_opt_dirty != 0);  /* UI 改了取值 → 下一帧核心重读并应用金手指 */
            g_opt_dirty = 0;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION: {
            unsigned *v = (unsigned *)data;
            *v = 2;   /* 答 2 核心（retro_common）才发 v2 结构体，金手指选项才会来 */
            return true;
        }
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS:
            /* 核心可用 JOYPAD_MASK 一次取 16 位；data 允许为 NULL（只探测能力） */
            return true;
        case RETRO_ENVIRONMENT_GET_INPUT_MAX_USERS: {
            unsigned *n = (unsigned *)data;
            if (n) *n = MAX_PLAYERS;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_VARIABLE: {
            struct retro_variable *var = (struct retro_variable *)data;
            if (!var || !var->key || !var->value) return false;
            int hit = -1;
            pthread_mutex_lock(&g_opt_lock);
            core_option *o = find_opt_locked(var->key);
            if (o) {
                for (int i = 0; i < o->n_values; i++) {
                    if (strcmp(o->values[i], var->value) == 0) { hit = i; break; }
                }
                if (hit >= 0) o->current = hit;   /* 核心发起（复位默认值），不标 dirty */
            }
            pthread_mutex_unlock(&g_opt_lock);
            return hit >= 0;
        }
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2: {
            struct retro_core_options_v2 *co = (struct retro_core_options_v2 *)data;
            if (!co || !co->definitions) return false;
            pthread_mutex_lock(&g_opt_lock);
            clear_options_locked();
            for (struct retro_core_option_v2_definition *d = co->definitions; d->key; d++)
                opt_add_locked(d->key, d->desc, d->default_value, d->values);
            int n = g_opt_count;
            pthread_mutex_unlock(&g_opt_lock);
            LOGI("core options captured (v2): %d", n);
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS: {
            /* 旧式 v1（不做版本协商直接发的核心）；只捕金手指前缀，其余照旧忽略 */
            struct retro_core_option_definition *co = (struct retro_core_option_definition *)data;
            if (!co) return false;
            pthread_mutex_lock(&g_opt_lock);
            clear_options_locked();
            for (; co->key; co++)
                opt_add_locked(co->key, co->desc, co->default_value, co->values);
            int n = g_opt_count;
            pthread_mutex_unlock(&g_opt_lock);
            LOGI("core options captured (v1): %d", n);
            return true;
        }
        case RETRO_ENVIRONMENT_SET_GEOMETRY:
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_MEMORY_MAPS:
        case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY:
        case RETRO_ENVIRONMENT_SET_SUPPORT_ACHIEVEMENTS:
            return true;    /* 前端不在乎：接受即忽略 */
        case RETRO_ENVIRONMENT_SET_MESSAGE: {
            struct retro_message *m = (struct retro_message *)data;
            if (m && m->msg) LOGI("core: %s", m->msg);
            return true;
        }
        default:
            return false;   /* VFS/HW render/log 等接口不支持 → 核心退回默认路径 */
    }
}

static void cb_input_poll(void) { /* 位图由 UI 线程持续更新，无需拉取 */ }

static int16_t cb_input_state(unsigned port, unsigned device, unsigned index, unsigned id) {
    (void)index;
    if (port >= MAX_PLAYERS) return 0;
    if (device != RETRO_DEVICE_JOYPAD) return 0;
    int32_t bits = (int32_t)ATOMIC_LOAD(g_input_bits[port]);
    if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t)bits;
    /* JOYPAD 只有 0..15 有效；L2/R2=12/13，L3/R3=14/15（不是 32） */
    if (id >= 16) return 0;
    return (int16_t)((bits >> id) & 1);
}

/* 不同核心的“第 3/4 人”接法不一样，统一在这里处理：
 *  - FCEUmm：port2/3 必须送 GAMEPAD 子类才会启用 FourScore（核心里比较的是子类 513）；
 *  - SNES9x：port0 送分线器（核心里自定义常量 257 = 子类 0），其余端口留空，
 *    核心内部再把 port0..3 映射回我们的 g_input_bits[0..3]；
 *  - FBNeo/其他：port0..3 全是普通 JOYPAD，够 4 人用；不支持的核心会自己忽略多余端口。
 */
static unsigned default_controller_device(unsigned port) {
    if (strstr(g_core_lib, "snes9x"))
        return port == 0 ? RETRO_DEVICE_SUBCLASS(RETRO_DEVICE_JOYPAD, 0) : RETRO_DEVICE_NONE;
    if (strstr(g_core_lib, "fceumm") && port >= 2 && port < 4)
        return RETRO_DEVICE_SUBCLASS(RETRO_DEVICE_JOYPAD, 1);
    return RETRO_DEVICE_JOYPAD;
}

static void set_default_controllers(void) {
    for (unsigned port = 0; port < MAX_PLAYERS; port++)
        core.set_controller_port_device(port, default_controller_device(port));
}

static void cb_audio_sample(int16_t left, int16_t right) {
    int16_t s[2] = {left, right};
    ring_write(s, 2);
}

static size_t cb_audio_sample_batch(const int16_t *data, size_t count) {
    ring_write(data, count * 2);
    return count;
}

/* 缓冲设成核心分辨率，由 SurfaceFlinger 硬件放大；禁止每帧软件拉伸到 1080p */
static int window_format_for_core(void) {
    return (g_buf_format == RETRO_PIXEL_FORMAT_RGB565)
        ? WINDOW_FORMAT_RGB_565 : WINDOW_FORMAT_RGBA_8888;
}

static void ensure_window_geometry(ANativeWindow *win, unsigned w, unsigned h) {
    int fmt = window_format_for_core();
    if ((int)w <= 0 || (int)h <= 0) return;
    if (g_win_req_w == w && g_win_req_h == h && g_win_req_fmt == fmt) return;
    ANativeWindow_setBuffersGeometry(win, (int)w, (int)h, fmt);
    g_win_req_w = w;
    g_win_req_h = h;
    g_win_req_fmt = fmt;
}

static void blit_frame(const void *src, unsigned w, unsigned h, size_t pitch,
                       unsigned bpp, ANativeWindow *win) {
    ensure_window_geometry(win, w, h);
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(win, &buf, NULL) < 0) return;
    if (!buf.bits) { ANativeWindow_unlockAndPost(win); return; }

    const int copy_h = (int)h < buf.height ? (int)h : buf.height;
    const int copy_w = (int)w < buf.width ? (int)w : buf.width;
    /* 用该帧捕获时记录的 bpp，不能读全局格式（核心可能中途切换像素格式） */
    const int xrgb = (bpp == 4);
    const int dst_rgb565 = (buf.format == WINDOW_FORMAT_RGB_565);

    if (!xrgb && dst_rgb565) {
        for (int y = 0; y < copy_h; y++) {
            const uint8_t *srow = (const uint8_t *)src + (size_t)y * pitch;
            uint8_t *drow = (uint8_t *)buf.bits + (size_t)y * (size_t)buf.stride * 2u;
            memcpy(drow, srow, (size_t)copy_w * 2u);
        }
    } else {
        /* WINDOW_FORMAT_RGBA_8888：内存 R,G,B,A */
        for (int y = 0; y < copy_h; y++) {
            const uint8_t *srow = (const uint8_t *)src + (size_t)y * pitch;
            uint32_t *drow = (uint32_t *)((char *)buf.bits + (size_t)y * (size_t)buf.stride * 4u);
            if (xrgb) {
                const uint32_t *s = (const uint32_t *)srow;
                for (int x = 0; x < copy_w; x++) {
                    uint32_t p = s[x];
                    uint32_t r = (p >> 16) & 0xFFu;
                    uint32_t g = (p >> 8) & 0xFFu;
                    uint32_t b = p & 0xFFu;
                    drow[x] = r | (g << 8) | (b << 16) | 0xFF000000u;
                }
            } else {
                const uint16_t *s = (const uint16_t *)srow;
                for (int x = 0; x < copy_w; x++) {
                    uint16_t p = s[x];
                    uint32_t r = ((p >> 11) & 0x1F) << 3,
                             g = ((p >> 5) & 0x3F) << 2,
                             b = (p & 0x1F) << 3;
                    drow[x] = r | (g << 8) | (b << 16) | 0xFF000000u;
                }
            }
        }
    }
    ANativeWindow_unlockAndPost(win);
}

static double g_video_ms, g_run_ms, g_audio_ms;

/*
 * 视频交接池：仿真线程只把帧 memcpy 进槽位就返回，真正阻塞在
 * ANativeWindow_lock 上的活儿丢给渲染线程。
 * 之前在仿真线程里直接 lock/post，一帧要等 SurfaceFlinger 放行 ~14ms，
 * 整个循环被显示管线的 ~50Hz 拖死，音频喂不饱 → 游戏慢 17%、音调偏低。
 */
#define VIDEO_SLOTS 3
typedef struct { uint8_t *px; size_t cap; unsigned w, h, bpp; } vslot;
static vslot g_vpool[VIDEO_SLOTS];
static volatile int g_vhead, g_vtail, g_vdropped;
static volatile int g_render_run;
static pthread_mutex_t g_frame_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_frame_cond = PTHREAD_COND_INITIALIZER;

static void vpool_free(void) {
    for (int i = 0; i < VIDEO_SLOTS; i++) { free(g_vpool[i].px); g_vpool[i].px = NULL; g_vpool[i].cap = 0; }
}

static void cb_video_refresh(const void *data, unsigned width, unsigned height, size_t pitch) {
    if (!data || !width || !height) return;
    int64_t t0 = now_ns();

    const int head = ATOMIC_LOAD(g_vhead);
    int next = (head + 1) % VIDEO_SLOTS;
    if (next == ATOMIC_LOAD(g_vtail)) {   /* 渲染线程跟不上：丢帧，绝不阻塞仿真 */
        g_vdropped++;
        return;
    }
    vslot *s = &g_vpool[head];
    /* 核心帧是原始格式（fbneo=RGB565 16bpp，fceumm 同样多为 565），
     * 每行只能拷 width*bpp 字节 —— 固定按 4bpp 拷会读越帧缓冲末尾，
     * x86_64 上直接踩保护页 SIGSEGV（真机 arm 布局宽松才侥幸没炸）。 */
    const unsigned bpp = (g_buf_format == RETRO_PIXEL_FORMAT_XRGB8888) ? 4u : 2u;
    size_t need = (size_t)width * height * bpp;
    if (s->cap < need) {
        uint8_t *np = realloc(s->px, need);
        if (!np) return;
        s->px = np;
        s->cap = need;
    }
    const uint8_t *src = (const uint8_t *)data;
    const size_t rowb = (size_t)width * bpp;
    for (unsigned y = 0; y < height; y++)
        memcpy(s->px + (size_t)y * rowb, src + (size_t)y * pitch, rowb);
    s->w = width;
    s->h = height;
    s->bpp = bpp;
    ATOMIC_STORE(g_vhead, next);   /* release：帧数据就绪后才让渲染线程取用 */
    pthread_mutex_lock(&g_frame_lock);
    pthread_cond_signal(&g_frame_cond);
    pthread_mutex_unlock(&g_frame_lock);
    g_video_ms += (double)(now_ns() - t0) / 1e6;
}

/* 渲染线程：只拿最新的帧 present，中间积压的丢掉。
 * 之所以必须跟仿真解耦：在仿真线程里 lock/post 会等 SurfaceFlinger 放行，
 * 整个循环被显示管线拖到 ~50Hz，音频喂不饱 → 游戏慢 17%、音调偏低。 */
static void *render_thread(void *arg) {
    (void)arg;
    int64_t win = now_ns();
    uint32_t blits = 0, nowin = 0;
    while (ATOMIC_LOAD(g_render_run)) {
        const int head = ATOMIC_LOAD(g_vhead);
        int tail = ATOMIC_LOAD(g_vtail);
        if (head == tail) {
            /* 等新帧信号（带 100ms 超时兜底，保证 g_render_run 变化能被及时看到） */
            pthread_mutex_lock(&g_frame_lock);
            if (ATOMIC_LOAD(g_vhead) == ATOMIC_LOAD(g_vtail) && ATOMIC_LOAD(g_render_run)) {
                struct timespec ts;
                clock_gettime(CLOCK_REALTIME, &ts);
                ts.tv_nsec += 100 * 1000 * 1000;
                if (ts.tv_nsec >= 1000000000L) {
                    ts.tv_sec++;
                    ts.tv_nsec -= 1000000000L;
                }
                pthread_cond_timedwait(&g_frame_cond, &g_frame_lock, &ts);
            }
            pthread_mutex_unlock(&g_frame_lock);
            continue;
        }
        int pick = (head - 1 + VIDEO_SLOTS) % VIDEO_SLOTS;   /* 最新一帧 */
        while (tail != pick) {                                /* 积压的全部丢弃 */
            int nx = (tail + 1) % VIDEO_SLOTS;
            if (nx == head) break;
            g_vdropped++;
            tail = nx;
            ATOMIC_STORE(g_vtail, tail);
        }
        vslot *s = &g_vpool[pick];
        pthread_mutex_lock(&g_surf_lock);
        if (g_window && s->px && s->bpp)
            { blit_frame(s->px, s->w, s->h, (size_t)s->w * s->bpp, s->bpp, g_window); blits++; }
        else nowin++;
        pthread_mutex_unlock(&g_surf_lock);
        /* blit 完成后才释放槽位：否则仿真线程会在 memcpy 期间复用同一块像素 */
        ATOMIC_STORE(g_vtail, (pick + 1) % VIDEO_SLOTS);

        int64_t t = now_ns();
        if (t - win >= 1000000000LL) {
            LOGI("render blits/s=%u nowindow=%u head=%d tail=%d", blits, nowin, g_vhead, g_vtail);
            win = t;
            blits = nowin = 0;
        }
    }
    return NULL;
}

/* ── 仿真线程 ──────────────────────────────────────────────────── */
static uint64_t g_samples_written;

static void drain_audio(JNIEnv *env, int16_t *scratch, size_t scratch_n) {
    if (!env || !g_audio_track || !g_write_mid || !g_audio_jbuf) return;
    size_t n;
    /* 每帧最多排约 2 帧音频，避免积压后 WRITE_BLOCKING 卡死一整段 */
    size_t budget = scratch_n;
    if (g_sample_rate > 0.0 && g_fps > 1.0) {
        size_t two_frames = (size_t)(g_sample_rate / g_fps * 2.0 * 2.0); /* 立体声样本数 */
        if (two_frames < budget) budget = two_frames;
        if (budget < 256) budget = 256;
    }
    size_t written = 0;
    while (written < budget && (n = ring_read(scratch, budget - written)) > 0) {
        (*env)->SetShortArrayRegion(env, g_audio_jbuf, 0, (jsize)n, scratch);
        /* AudioTrack.write(short[], int, int, int)：mode 0 = WRITE_BLOCKING */
        (*env)->CallIntMethod(env, g_audio_track, g_write_mid, g_audio_jbuf, 0, (jsize)n, 0);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); break; }
        written += n;
    }
    g_samples_written += written;
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

/* 在仿真线程里应用待下发的金手指：整表替换语义
 * （retro_cheat_reset 清空 → 逐条 set，避免多次切换后重复叠加）。 */
static void apply_cheats_if_dirty(void) {
    if (!g_cheat_dirty) return;
    if (!core.cheat_reset || !core.cheat_set) { g_cheat_dirty = 0; return; }
    pthread_mutex_lock(&g_cheat_lock);
    g_cheat_dirty = 0;
    core.cheat_reset();
    for (int i = 0; i < g_cheat_count; i++) {
        if (g_cheat_codes[i]) core.cheat_set((unsigned)i, true, g_cheat_codes[i]);
    }
    int n = g_cheat_count;
    pthread_mutex_unlock(&g_cheat_lock);
    LOGI("cheats applied: %d", n);
}

/* 仿真线程侧：执行一次待处理的存档/读档请求 */
static void serve_state_request(void) {
    if (!ATOMIC_LOAD(g_state_req)) return;
    pthread_mutex_lock(&g_state_lock);
    int req = g_state_req;
    if (req == 0) {
        pthread_mutex_unlock(&g_state_lock);
        return;
    }
    bool ok = false;
    if (req == 1) {
        if (core.serialize && g_state_out && g_state_out_cap > 0)
            ok = core.serialize(g_state_out, g_state_out_cap);
    } else if (req == 2) {
        if (core.unserialize && g_state_in && g_state_in_len > 0)
            ok = core.unserialize(g_state_in, g_state_in_len);
        if (ok) g_cheat_dirty = 1;   /* 读档重建 RAM 读处理器：金手指整表重放 */
    }
    g_state_ok = ok;
    g_state_req = 0;
    g_state_done = 1;
    pthread_cond_broadcast(&g_state_cond);
    pthread_mutex_unlock(&g_state_lock);
}

/* 调用方侧：投递请求并等待结果（最多 2 秒）。返回是否成功。 */
static bool run_on_emu_thread(int req, void *out, size_t out_cap,
                              const void *in, size_t in_len) {
    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += 2;

    pthread_mutex_lock(&g_state_lock);
    g_state_out = out;
    g_state_out_cap = out_cap;
    g_state_in = in;
    g_state_in_len = in_len;
    g_state_done = 0;
    g_state_ok = 0;
    ATOMIC_STORE(g_state_req, req);

    int rc = 0;
    while (!g_state_done && rc == 0)
        rc = pthread_cond_timedwait(&g_state_cond, &g_state_lock, &deadline);

    bool ok = g_state_done && g_state_ok;
    if (!g_state_done) {
        /* 仿真线程没接手（未启动/已退出/长时间阻塞）：撤回请求，缓冲仍归调用方 */
        ATOMIC_STORE(g_state_req, 0);
    }
    g_state_out = NULL;
    g_state_out_cap = 0;
    g_state_in = NULL;
    g_state_in_len = 0;
    g_state_done = 0;
    g_state_ok = 0;
    pthread_mutex_unlock(&g_state_lock);
    return ok;
}

/* 收尾时清理队列状态（调用点保证仿真线程已 join，不会再有消费者） */
static void reset_state_queue(void) {
    pthread_mutex_lock(&g_state_lock);
    ATOMIC_STORE(g_state_req, 0);
    g_state_out = NULL;
    g_state_out_cap = 0;
    g_state_in = NULL;
    g_state_in_len = 0;
    g_state_done = 0;
    g_state_ok = 0;
    pthread_mutex_unlock(&g_state_lock);
}

static void *emu_thread(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    /* 仿真线程必须 Attach：GetEnv 在未附着线程上永远失败，音频环永远排不空 */
    if (!g_jvm || (*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) {
        LOGE("emu_thread AttachCurrentThread failed");
        ATOMIC_STORE(g_running, 0);   /* 别让 UI 以为还在跑：无帧无音频 */
        return NULL;
    }
    const int64_t frame_ns = (int64_t)(1e9 / (g_fps > 1.0 ? g_fps : 60.0));
    int16_t *scratch = malloc(4096 * sizeof(int16_t));
    if (!scratch) {
        LOGE("emu_thread scratch alloc failed");
        (*g_jvm)->DetachCurrentThread(g_jvm);
        ATOMIC_STORE(g_running, 0);
        return NULL;
    }
    int64_t stat_win = now_ns();
    uint32_t stat_frames = 0;
    uint64_t stat_samples = g_samples_written;

    while (ATOMIC_LOAD(g_running)) {
        /* 金手指在暂停判定之前应用：暂停中开关金手指也要能立刻生效 */
        apply_cheats_if_dirty();
        /* 存档/读档同样不受暂停影响：暂停中也能存档，存完可继续玩 */
        serve_state_request();
        if (ATOMIC_LOAD(g_reset_request)) {
            ATOMIC_STORE(g_reset_request, 0);
            if (core.reset) core.reset();   /* 不能在 video_refresh 回调里重入核心 */
            g_cheat_dirty = 1;              /* 重置会重建 RAM 读处理器，金手指需整表重放 */
        }
        if (ATOMIC_LOAD(g_paused)) {
            struct timespec s = {0, 20 * 1000 * 1000};
            nanosleep(&s, NULL);
            continue;
        }
        int64_t t0 = now_ns();
        core.run();                     /* 内部回调出视频+音频 */
        int64_t t1 = now_ns();
        drain_audio(env, scratch, 4096);
        stat_frames++;
        g_run_ms += (double)(t1 - t0) / 1e6;
        g_audio_ms += (double)(now_ns() - t1) / 1e6;

        /* 有 AudioTrack 时 WRITE_BLOCKING 就是时钟；再 nanosleep 会叠成半速卡顿 */
        if (!g_audio_track) {
            int64_t spent = now_ns() - t0;
            if (spent < frame_ns) {
                struct timespec s = {0, (long)(frame_ns - spent)};
                nanosleep(&s, NULL);
            }
        }

        int64_t stat_now = now_ns();
        if (stat_now - stat_win >= 5000000000LL) {
            double measured = stat_frames * 1e9 / (double)(stat_now - stat_win);
            double rate = (double)(g_samples_written - stat_samples) / 2.0 * 1e9 / (double)(stat_now - stat_win);
            LOGI("fps measured=%.2f target=%.2f audio=%d frames/s=%.0f/%.0f run=%.1f vid=%.1f aud=%.1f drop=%d",
                 measured, g_fps, g_audio_track ? 1 : 0, rate, g_sample_rate / 2.0,
                 g_run_ms / stat_frames, g_video_ms / stat_frames, g_audio_ms / stat_frames, g_vdropped);
            stat_win = stat_now;
            stat_frames = 0;
            stat_samples = g_samples_written;
            g_run_ms = g_video_ms = g_audio_ms = 0;
            g_vdropped = 0;
        }
    }
    free(scratch);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    return NULL;
}

/* SRAM（电池存档）落盘 / 吃回 */
static void sram_file_path(char *out, size_t cap) {
    snprintf(out, cap, "%s.sram", g_rom_path);
}

static void save_sram_to_disk(void) {
    if (!core.get_memory_data || !core.get_memory_size) return;
    void *sram = core.get_memory_data(RETRO_MEMORY_SAVE_RAM);
    size_t sz = core.get_memory_size(RETRO_MEMORY_SAVE_RAM);
    if (!sram || !sz) return;
    char path[1300], tmp[1310];
    sram_file_path(path, sizeof(path));
    snprintf(tmp, sizeof(tmp), "%s.tmp", path);
    FILE *f = fopen(tmp, "wb");
    if (!f) { LOGE("sram open failed %s", tmp); return; }
    size_t wrote = fwrite(sram, 1, sz, f);
    int closed = fclose(f);
    if (wrote != sz || closed != 0 || rename(tmp, path) != 0) {
        LOGE("sram write failed (%zu/%zu), keeping previous file", wrote, sz);
        remove(tmp);
        return;
    }
    LOGI("sram saved %zu bytes", sz);
}

static void load_sram_from_disk(void) {
    if (!core.get_memory_data || !core.get_memory_size) return;
    void *sram = core.get_memory_data(RETRO_MEMORY_SAVE_RAM);
    size_t sz = core.get_memory_size(RETRO_MEMORY_SAVE_RAM);
    if (!sram || !sz) return;
    char path[1300];
    sram_file_path(path, sizeof(path));
    FILE *f = fopen(path, "rb");
    if (!f) return;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n > 0 && (size_t)n <= sz && fread(sram, 1, (size_t)n, f) == (size_t)n)
        LOGI("sram restored %ld bytes", n);
    fclose(f);
}

/* 加载 ROM：need_fullpath=false 的核心优先喂内存（不落盘路线），
 * 这类核心可能整局持有 data 指针 → 缓冲区存全局，stop 时释放。 */
static bool try_load_rom(void) {
    struct retro_game_info gi;
    memset(&gi, 0, sizeof(gi));
    gi.path = g_rom_path;

    struct retro_system_info si;
    memset(&si, 0, sizeof(si));
    core.get_system_info(&si);

    if (!si.need_fullpath) {
        FILE *f = fopen(g_rom_path, "rb");
        if (f) {
            fseek(f, 0, SEEK_END);
            long sz = ftell(f);
            fseek(f, 0, SEEK_SET);
            void *buf = (sz > 0) ? malloc((size_t)sz) : NULL;
            if (buf && fread(buf, 1, (size_t)sz, f) == (size_t)sz) {
                struct retro_game_info mi = gi;
                mi.data = buf;
                mi.size = (size_t)sz;
                if (core.load_game(&mi)) {
                    fclose(f);
                    free(g_rom_data_keep);
                    g_rom_data_keep = buf;
                    return true;
                }
            }
            free(buf);
            fclose(f);
        }
    }
    return core.load_game(&gi);
}

/* 统一收尾：nativeStop 与 loadCore 失败回滚共用（调用方必须持有 g_session_lock）。
 * 先停线程再拆核心，避免 retro_run / AudioTrack.write 运行时被 dlclose。 */
static void release_session_locked(JNIEnv *env, bool save_sram) {
    ATOMIC_STORE(g_running, 0);
    if (g_emu_started) {
        pthread_join(g_emu_thread, NULL);
        g_emu_started = 0;
    }
    /* 仿真线程已退出：清掉可能残留的存档/读档请求，避免下一个会话误执行 */
    reset_state_queue();
    if (save_sram && g_core_inited) save_sram_to_disk();

    ATOMIC_STORE(g_render_run, 0);
    pthread_mutex_lock(&g_frame_lock);
    pthread_cond_broadcast(&g_frame_cond);
    pthread_mutex_unlock(&g_frame_lock);
    if (g_render_started) {
        pthread_join(g_render_thread, NULL);
        g_render_started = 0;
    }
    vpool_free();

    if (g_core_inited) {
        if (core.unload_game) core.unload_game();
        if (core.deinit) core.deinit();
        g_core_inited = 0;
    }
    if (env) {
        if (g_audio_track) { (*env)->DeleteGlobalRef(env, g_audio_track); g_audio_track = NULL; }
        if (g_audio_jbuf) { (*env)->DeleteGlobalRef(env, g_audio_jbuf); g_audio_jbuf = NULL; }
    }
    g_write_mid = NULL;
    pthread_mutex_lock(&g_surf_lock);
    if (g_window) { ANativeWindow_release(g_window); g_window = NULL; }
    pthread_mutex_unlock(&g_surf_lock);

    free(g_audio_ring);
    g_audio_ring = NULL;
    ATOMIC_STORE(g_audio_head, 0);
    ATOMIC_STORE(g_audio_tail, 0);
    free(g_rom_data_keep);
    g_rom_data_keep = NULL;
    ATOMIC_STORE(g_vhead, 0);
    ATOMIC_STORE(g_vtail, 0);

    pthread_mutex_lock(&g_cheat_lock);
    if (g_cheat_codes) {
        for (int i = 0; i < g_cheat_count; i++) free(g_cheat_codes[i]);
        free(g_cheat_codes);
        g_cheat_codes = NULL;
    }
    g_cheat_count = 0;
    ATOMIC_STORE(g_cheat_dirty, 0);
    pthread_mutex_unlock(&g_cheat_lock);

    pthread_mutex_lock(&g_opt_lock);
    clear_options_locked();
    pthread_mutex_unlock(&g_opt_lock);

    if (core.handle) { dlclose(core.handle); core.handle = NULL; }
    memset(&core, 0, sizeof(core));
}

/* 从零建立一个完整会话（dlopen → init → load_game）：首次加载与 FBNeo 换 ROM
 * 兜底共用。失败时 release_session_locked 会把 dlopen/init/audio ring 全部回滚，
 * 因此兜底必须重新走一遍整套流程，不能依赖上一个失败实例的残留句柄。
 * 全程持有 g_session_lock，与 stop / 存档读档互斥。 */
static jboolean load_core_session(JNIEnv *env, const char *lib,
                                  const char *system_dir, const char *rom_path) {
    pthread_mutex_lock(&g_session_lock);
    jboolean ok = JNI_FALSE;
    if (ATOMIC_LOAD(g_running)) {
        LOGE("loadCore rejected: previous session still running");
        goto done;
    }
    /* 兜底重载时传入的就是 g_core_lib 本身，snprintf 自拷贝到同一缓冲区是未定义行为 */
    if (lib && lib != g_core_lib)
        snprintf(g_core_lib, sizeof(g_core_lib), "%s", lib);
    if (core.handle) release_session_locked(env, false);   /* 清掉上一次失败留下的半截会话 */

    core.handle = dlopen(g_core_lib, RTLD_NOW | RTLD_LOCAL);
    if (!core.handle) {
        LOGE("dlopen failed: %s", dlerror());
        goto done;
    }
    if (!resolve_core_symbols()) { release_session_locked(env, false); goto done; }
    if (core.api_version() != RETRO_API_VERSION) {
        LOGE("retro api mismatch: core=%u frontend=%u", core.api_version(), RETRO_API_VERSION);
        release_session_locked(env, false);
        goto done;
    }

    /* 兜底重载时传入的就是 g_system_dir 本身，snprintf 自拷贝到同一缓冲区是未定义行为 */
    if (system_dir != g_system_dir)
        snprintf(g_system_dir, sizeof(g_system_dir), "%s", system_dir ? system_dir : "");
    snprintf(g_rom_path, sizeof(g_rom_path), "%s", rom_path ? rom_path : "");

    g_audio_ring = malloc(AUDIO_RING_SAMPLES * sizeof(int16_t));
    if (!g_audio_ring) {
        LOGE("audio ring alloc failed");
        release_session_locked(env, false);
        goto done;
    }
    ATOMIC_STORE(g_audio_head, 0);
    ATOMIC_STORE(g_audio_tail, 0);
    g_buf_format = RETRO_PIXEL_FORMAT_XRGB8888;
    for (unsigned p = 0; p < MAX_PLAYERS; p++)
        ATOMIC_STORE(g_input_bits[p], 0);
    ATOMIC_STORE(g_paused, 0);
    ATOMIC_STORE(g_reset_request, 0);
    pthread_mutex_lock(&g_opt_lock);
    clear_options_locked();   /* 新会话：上一局的金手指选项全部作废 */
    pthread_mutex_unlock(&g_opt_lock);

    /* libretro 生命周期规定 set_environment 必须先于 init：
     * FCEUmm 的 retro_init 里会立刻调 environ_cb(GET_LOG_INTERFACE)，
     * 先 init 会 blr NULL 直接段错误（实测崩溃栈 retro_init+84）。 */
    core.set_environment(cb_environment);
    core.init();
    g_core_inited = 1;
    core.set_video_refresh(cb_video_refresh);
    core.set_input_poll(cb_input_poll);
    core.set_input_state(cb_input_state);
    core.set_audio_sample(cb_audio_sample);
    core.set_audio_sample_batch(cb_audio_sample_batch);
    set_default_controllers();

    if (!try_load_rom()) {
        LOGE("retro_load_game failed: %s", g_rom_path);
        release_session_locked(env, false);
        goto done;
    }

    struct retro_system_av_info av;
    memset(&av, 0, sizeof(av));
    core.get_av_info(&av);
    g_base_w = av.geometry.base_width;
    g_base_h = av.geometry.base_height;
    g_aspect = av.geometry.aspect_ratio;
    g_fps = av.timing.fps;
    g_sample_rate = av.timing.sample_rate;
    LOGI("loaded ok: base=%ux%u fps=%.3f rate=%.0f fmt=%u",
         g_base_w, g_base_h, g_fps, g_sample_rate, g_buf_format);
    ok = JNI_TRUE;
done:
    pthread_mutex_unlock(&g_session_lock);
    return ok;
}

/* ── JNI 入口 ──────────────────────────────────────────────────── */
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    (void)reserved;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_com_xbw_tv_core_RetroCore_nativeLoadCore(JNIEnv *env, jclass cls, jstring coreLib,
                                              jstring systemDir, jstring romPath) {
    (void)cls;
    const char *lib = (*env)->GetStringUTFChars(env, coreLib, NULL);
    const char *sd = (*env)->GetStringUTFChars(env, systemDir, NULL);
    const char *rp = (*env)->GetStringUTFChars(env, romPath, NULL);
    jboolean ok = load_core_session(env, lib, sd, rp);
    if (lib) (*env)->ReleaseStringUTFChars(env, coreLib, lib);
    if (sd) (*env)->ReleaseStringUTFChars(env, systemDir, sd);
    if (rp) (*env)->ReleaseStringUTFChars(env, romPath, rp);
    return ok;
}

/* AudioTrack（Java 侧创建，WRITE_BLOCKING 模式）注入给仿真线程排空音频环 */
JNIEXPORT void JNICALL
Java_com_xbw_tv_core_RetroCore_nativeSetAudioTrack(JNIEnv *env, jclass cls, jobject track) {
    (void)cls;
    if (g_audio_track) { (*env)->DeleteGlobalRef(env, g_audio_track); g_audio_track = NULL; }
    g_write_mid = NULL;
    if (!track) return;
    g_audio_track = (*env)->NewGlobalRef(env, track);
    jclass c = (*env)->GetObjectClass(env, track);
    g_write_mid = g_audio_track && c ? (*env)->GetMethodID(env, c, "write", "([SIII)I") : NULL;
    if (c) (*env)->DeleteLocalRef(env, c);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        g_write_mid = NULL;
    }
    if (!g_audio_jbuf) {
        jshortArray a = (*env)->NewShortArray(env, 4096);
        g_audio_jbuf = (*env)->NewGlobalRef(env, a);
        (*env)->DeleteLocalRef(env, a);
    }
}

JNIEXPORT void JNICALL
Java_com_xbw_tv_core_RetroCore_nativeSetSurface(JNIEnv *env, jclass cls, jobject surface) {
    (void)cls;
    ANativeWindow *nw = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    pthread_mutex_lock(&g_surf_lock);
    if (g_window) ANativeWindow_release(g_window);
    g_window = nw;
    g_win_req_w = g_win_req_h = 0;
    g_win_req_fmt = -1;
    if (nw) {
        unsigned bw = g_base_w ? g_base_w : 256;
        unsigned bh = g_base_h ? g_base_h : 240;
        ensure_window_geometry(nw, bw, bh);
    }
    pthread_mutex_unlock(&g_surf_lock);
}

JNIEXPORT void JNICALL
Java_com_xbw_tv_core_RetroCore_nativeSetInput(JNIEnv *env, jclass cls, jint player, jint bits) {
    (void)env; (void)cls;
    if (player < 0 || player >= MAX_PLAYERS) return;
    ATOMIC_STORE(g_input_bits[player], (int32_t)bits);
}

JNIEXPORT jboolean JNICALL Java_com_xbw_tv_core_RetroCore_nativeStart(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    ATOMIC_STORE(g_paused, 0);
    ATOMIC_STORE(g_vhead, 0);
    ATOMIC_STORE(g_vtail, 0);
    g_vdropped = 0;

    /* SRAM 必须在仿真线程启动前吃回，否则首帧可能用空存档运行 */
    load_sram_from_disk();

    ATOMIC_STORE(g_render_run, 1);
    if (pthread_create(&g_render_thread, NULL, render_thread, NULL) == 0) {
        g_render_started = 1;
    } else {
        LOGE("render thread create failed");
        ATOMIC_STORE(g_render_run, 0);
    }
    ATOMIC_STORE(g_running, 1);
    if (pthread_create(&g_emu_thread, NULL, emu_thread, NULL) != 0) {
        LOGE("emu thread create failed");
        ATOMIC_STORE(g_running, 0);
        ATOMIC_STORE(g_render_run, 0);
        if (g_render_started) { pthread_join(g_render_thread, NULL); g_render_started = 0; }
        return JNI_FALSE;
    }
    g_emu_started = 1;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_xbw_tv_core_RetroCore_nativeSetPaused(JNIEnv *env, jclass cls, jboolean p) {
    (void)env; (void)cls;
    ATOMIC_STORE(g_paused, p ? 1 : 0);
}

JNIEXPORT void JNICALL Java_com_xbw_tv_core_RetroCore_nativeReset(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    ATOMIC_STORE(g_reset_request, 1);
}

JNIEXPORT jbyteArray JNICALL Java_com_xbw_tv_core_RetroCore_nativeSaveState(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_session_lock);
    jbyteArray out = NULL;
    if (!core.serialize_size || !core.serialize) goto done;
    size_t sz = core.serialize_size();
    if (!sz) goto done;
    void *buf = malloc(sz);
    if (!buf) goto done;
    bool ok;
    if (ATOMIC_LOAD(g_running) && g_emu_started) {
        /* 仿真线程在跑：serialize 只能由它调用（和 retro_run 串行，否则状态被抢坏） */
        ok = run_on_emu_thread(1, buf, sz, NULL, 0);
    } else {
        /* 仿真线程未启动：当前线程独占核心，直接序列化 */
        ok = core.serialize(buf, sz);
    }
    if (!ok) {
        free(buf);
        goto done;
    }
    /* libretro 原型是 retro_serialize(void *data, size_t len)：
     * 少传 len 时 x1 是脏寄存器，FCEUmm 会直接拒绝，别的核可能越界写。
     * 结果拷进 Java 字节数组；loadState 按同一长度校验。 */
    out = (*env)->NewByteArray(env, (jsize)sz);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)sz, (jbyte *)buf);
    free(buf);
done:
    pthread_mutex_unlock(&g_session_lock);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_xbw_tv_core_RetroCore_nativeLoadState(JNIEnv *env, jclass cls, jbyteArray data) {
    (void)cls;
    pthread_mutex_lock(&g_session_lock);
    jboolean result = JNI_FALSE;
    if (!core.unserialize || !data) goto done;
    jsize n = (*env)->GetArrayLength(env, data);
    if (n <= 0) goto done;
    jbyte *p = (*env)->GetByteArrayElements(env, data, NULL);
    if (!p) goto done;
    bool ok;
    if (ATOMIC_LOAD(g_running) && g_emu_started) {
        /* 同存档：unserialize 也交给仿真线程，这里等它让出一帧（上限 2 秒） */
        ok = run_on_emu_thread(2, NULL, 0, p, (size_t)n);
    } else {
        ok = core.unserialize(p, (size_t)n);
        if (ok) g_cheat_dirty = 1;
    }
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
    result = ok ? JNI_TRUE : JNI_FALSE;
done:
    pthread_mutex_unlock(&g_session_lock);
    return result;
}

/* 退出前调用：SRAM 落盘（在 stop 拆核心之前！） */
JNIEXPORT void JNICALL Java_com_xbw_tv_core_RetroCore_nativeSaveSram(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_session_lock);
    save_sram_to_disk();
    pthread_mutex_unlock(&g_session_lock);
}

JNIEXPORT void JNICALL
Java_com_xbw_tv_core_RetroCore_nativeSetCheats(JNIEnv *env, jclass cls, jobjectArray codes) {
    (void)cls;
    int n = codes ? (*env)->GetArrayLength(env, codes) : 0;
    char **arr = NULL;
    if (n > 0) {
        arr = calloc((size_t)n, sizeof(char *));
        if (!arr) return;
        for (int i = 0; i < n; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, codes, i);
            if (!js) continue;
            const char *s = (*env)->GetStringUTFChars(env, js, NULL);
            if (s) {
                arr[i] = strdup(s);
                (*env)->ReleaseStringUTFChars(env, js, s);
            }
            (*env)->DeleteLocalRef(env, js);   /* 条数可能上百，及时回收局部引用 */
        }
    }
    pthread_mutex_lock(&g_cheat_lock);
    char **old = g_cheat_codes;
    int oldn = g_cheat_count;
    g_cheat_codes = arr;
    g_cheat_count = n;
    g_cheat_dirty = 1;
    if (old) {
        for (int i = 0; i < oldn; i++) free(old[i]);
        free(old);
    }
    pthread_mutex_unlock(&g_cheat_lock);
    LOGI("cheats set: %d", n);
}

/* ── core options 的 JNI 桥（街机金手指 UI 用）────────────────────
 * 导出格式：key␟desc␟currentIdx␟defaultIdx␟value0␟value1…（␟=0x1F 分隔） */
JNIEXPORT jobjectArray JNICALL
Java_com_xbw_tv_core_RetroCore_nativeGetCoreOptions(JNIEnv *env, jclass cls) {
    (void)cls;
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    if (!str_cls) return NULL;
    pthread_mutex_lock(&g_opt_lock);
    jobjectArray out = (*env)->NewObjectArray(env, g_opt_count, str_cls, NULL);
    (*env)->DeleteLocalRef(env, str_cls);
    if (!out) { pthread_mutex_unlock(&g_opt_lock); return NULL; }
    for (int i = 0; i < g_opt_count; i++) {
        core_option *o = &g_opts[i];
        size_t len = strlen(o->key) + strlen(o->desc) + 40;
        for (int j = 0; j < o->n_values; j++) len += strlen(o->values[j]) + 2;
        char *buf = (char *)malloc(len);
        if (!buf) continue;
        char *p = buf;
        p += sprintf(p, "%s\x1F%s\x1F%d\x1F%d", o->key, o->desc, o->current, o->def_idx);
        for (int j = 0; j < o->n_values; j++) p += sprintf(p, "\x1F%s", o->values[j]);
        jstring js = (*env)->NewStringUTF(env, buf);
        if ((*env)->ExceptionCheck(env)) {
            /* ini 里若混入非法 UTF-8 别让整个面板崩掉，退化为只显示 key */
            (*env)->ExceptionClear(env);
            js = (*env)->NewStringUTF(env, o->key);
        }
        if (js) {
            (*env)->SetObjectArrayElement(env, out, i, js);
            (*env)->DeleteLocalRef(env, js);
        }
        free(buf);
    }
    pthread_mutex_unlock(&g_opt_lock);
    return out;
}

/* UI 环切某个选项的取值：改 current 并标 dirty，下一帧核心自己重读应用 */
JNIEXPORT void JNICALL Java_com_xbw_tv_core_RetroCore_nativeSetCoreOption(JNIEnv *env, jclass cls, jstring key, jint index) {
    (void)cls;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    if (!k) return;
    pthread_mutex_lock(&g_opt_lock);
    core_option *o = find_opt_locked(k);
    if (o && index >= 0 && index < o->n_values && index != o->current) {
        o->current = index;
        g_opt_dirty = 1;
    }
    pthread_mutex_unlock(&g_opt_lock);
    (*env)->ReleaseStringUTFChars(env, key, k);
}

/* 修改版 zip 的驱动名可能不在本版 FBNeo 数据表里 → loadCore 失败并已回滚。
 * 这里用记住的核心路径重新建会话、换装基础版 zip。仅在仿真线程启动前调用。 */
JNIEXPORT jboolean JNICALL
Java_com_xbw_tv_core_RetroCore_nativeLoadAlternativeRom(JNIEnv *env, jclass cls, jstring romPath) {
    (void)cls;
    if (!g_core_lib[0] || ATOMIC_LOAD(g_running)) return JNI_FALSE;
    const char *rp = (*env)->GetStringUTFChars(env, romPath, NULL);
    jboolean ok = load_core_session(env, g_core_lib, g_system_dir, rp);
    if (rp) (*env)->ReleaseStringUTFChars(env, romPath, rp);
    return ok;
}

JNIEXPORT jintArray JNICALL Java_com_xbw_tv_core_RetroCore_nativeAvInfo(JNIEnv *env, jclass cls) {
    (void)cls;
    jintArray a = (*env)->NewIntArray(env, 5);
    if (!a) return NULL;
    jint v[5] = {(jint)g_base_w, (jint)g_base_h, (jint)(g_fps * 100), (jint)g_sample_rate,
                 (jint)(g_aspect * 1000.0f)};
    (*env)->SetIntArrayRegion(env, a, 0, 5, v);
    return a;
}

JNIEXPORT void JNICALL Java_com_xbw_tv_core_RetroCore_nativeStop(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_session_lock);
    if (ATOMIC_LOAD(g_running) || core.handle)
        release_session_locked(env, true);
    pthread_mutex_unlock(&g_session_lock);
}


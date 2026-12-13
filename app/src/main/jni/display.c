// SPDX-License-Identifier: GPL-3.0-or-later

// Zero-copy display link (kernel/display_link.h) for Android SurfaceControl (API 29+).
// Receives AHardwareBuffer handles and acquire fences from gpu-host over an abstract
// SOCK_SEQPACKET Unix socket, presents them via ASurfaceControl/ASurfaceTransaction, and
// returns release fences to the host when SurfaceFlinger finishes scanning out each frame.

#define _GNU_SOURCE
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/rect.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "display_link.h"

#define TAG "iDroidDisplay"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

enum { kBuffers = 16 };

typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;
typedef void (*ASurfaceTransaction_OnComplete)(void* context, ASurfaceTransactionStats* stats);

static ASurfaceControl* (*p_ctrl_create)(ANativeWindow*, const char*);
static void (*p_ctrl_release)(ASurfaceControl*);
static ASurfaceTransaction* (*p_tx_create)(void);
static void (*p_tx_delete)(ASurfaceTransaction*);
static void (*p_tx_apply)(ASurfaceTransaction*);
static void (*p_tx_set_buffer)(ASurfaceTransaction*, ASurfaceControl*, AHardwareBuffer*, int);
static void (*p_tx_set_geometry)(ASurfaceTransaction*, ASurfaceControl*, const ARect*, const ARect*, int32_t);
static void (*p_tx_set_visibility)(ASurfaceTransaction*, ASurfaceControl*, int8_t);
static void (*p_tx_set_alpha)(ASurfaceTransaction*, ASurfaceControl*, float);
static void (*p_tx_set_z)(ASurfaceTransaction*, ASurfaceControl*, int32_t);
static void (*p_tx_set_frame_rate)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t);
static void (*p_tx_set_frame_rate_compat)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t);
static void (*p_tx_set_on_complete)(ASurfaceTransaction*, void*, ASurfaceTransaction_OnComplete);
static int (*p_stats_prev_release_fence)(ASurfaceTransactionStats*, ASurfaceControl*);

static bool g_sc_loaded = false;

static void load_surface_control(void) {
  void* lib = dlopen("libandroid.so", RTLD_NOW);
  if (!lib) return;
  p_ctrl_create = dlsym(lib, "ASurfaceControl_createFromWindow");
  p_ctrl_release = dlsym(lib, "ASurfaceControl_release");
  p_tx_create = dlsym(lib, "ASurfaceTransaction_create");
  p_tx_delete = dlsym(lib, "ASurfaceTransaction_delete");
  p_tx_apply = dlsym(lib, "ASurfaceTransaction_apply");
  p_tx_set_buffer = dlsym(lib, "ASurfaceTransaction_setBuffer");
  p_tx_set_geometry = dlsym(lib, "ASurfaceTransaction_setGeometry");
  p_tx_set_visibility = dlsym(lib, "ASurfaceTransaction_setVisibility");
  p_tx_set_alpha = dlsym(lib, "ASurfaceTransaction_setBufferAlpha");
  p_tx_set_z = dlsym(lib, "ASurfaceTransaction_setZOrder");
  p_tx_set_frame_rate = dlsym(lib, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
  p_tx_set_frame_rate_compat = dlsym(lib, "ASurfaceTransaction_setFrameRate");
  p_tx_set_on_complete = dlsym(lib, "ASurfaceTransaction_setOnComplete");
  p_stats_prev_release_fence = dlsym(lib, "ASurfaceTransactionStats_getPreviousReleaseFenceFd");

  g_sc_loaded = p_ctrl_create && p_ctrl_release && p_tx_create && p_tx_delete &&
                p_tx_apply && p_tx_set_buffer && p_tx_set_geometry && p_tx_set_visibility;
}

typedef struct {
  uint64_t id;
  uint32_t width;
  uint32_t height;
  AHardwareBuffer* buffer;
  uint64_t last_used;
} CachedBuffer;

typedef struct {
  uint64_t client_gen;
  uint32_t prev_seq;
  ASurfaceControl* ctrl;
} ReleaseContext;

static JavaVM* g_vm = NULL;
static jclass g_cls = NULL;
static jmethodID g_on_frame_size = NULL;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_send_lock = PTHREAD_MUTEX_INITIALIZER;

static ANativeWindow* g_window = NULL;
static ASurfaceControl* g_ctrl = NULL;
static int g_left = 0;
static int g_top = 0;
static int g_width = 0;
static int g_height = 0;
static bool g_panel_on = true;
static float g_alpha = 1.0f;
static float g_frame_rate = 0.0f;
static int g_perf_mode = 0;

static uint64_t g_frames = 0;
static uint64_t g_frame_size = 0;

static int g_client_fd = -1;
static uint64_t g_client_gen = 0;
static uint32_t g_active_seq = 0;

static CachedBuffer g_cache[kBuffers];
static uint64_t g_use_tick = 0;

static void notify_frame_size(void) {
  if (!g_vm || !g_cls || !g_on_frame_size) return;
  JNIEnv* env = NULL;
  bool attached = false;
  if ((*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
    attached = true;
  }
  if (env) {
    (*env)->CallStaticVoidMethod(env, g_cls, g_on_frame_size);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  }
  if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cache_clear_locked(void) {
  for (int i = 0; i < kBuffers; ++i) {
    if (g_cache[i].buffer) {
      AHardwareBuffer_release(g_cache[i].buffer);
      g_cache[i].buffer = NULL;
    }
    g_cache[i].id = 0;
    g_cache[i].width = 0;
    g_cache[i].height = 0;
    g_cache[i].last_used = 0;
  }
}

static void cache_put(uint64_t id, uint32_t width, uint32_t height, AHardwareBuffer* buf) {
  pthread_mutex_lock(&g_lock);
  int slot = -1;
  uint64_t oldest = UINT64_MAX;
  for (int i = 0; i < kBuffers; ++i) {
    if (g_cache[i].id == id && g_cache[i].buffer != NULL) {
      AHardwareBuffer_release(g_cache[i].buffer);
      slot = i;
      break;
    }
    if (!g_cache[i].buffer) {
      slot = i;
      break;
    }
    if (g_cache[i].last_used < oldest) {
      oldest = g_cache[i].last_used;
      slot = i;
    }
  }
  if (slot >= 0) {
    if (g_cache[slot].buffer && g_cache[slot].id != id) {
      AHardwareBuffer_release(g_cache[slot].buffer);
    }
    g_cache[slot].id = id;
    g_cache[slot].width = width;
    g_cache[slot].height = height;
    g_cache[slot].buffer = buf;
    g_cache[slot].last_used = ++g_use_tick;
  } else {
    AHardwareBuffer_release(buf);
  }
  pthread_mutex_unlock(&g_lock);
}

static void send_packet(int fd, uint64_t gen, const struct DisplayPacket* pkt, int attach_fd) {
  if (fd < 0) {
    if (attach_fd >= 0) close(attach_fd);
    return;
  }
  pthread_mutex_lock(&g_send_lock);
  if (fd == g_client_fd && gen == g_client_gen) {
    struct iovec iov = {(void*)pkt, sizeof(*pkt)};
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int))];
    if (attach_fd >= 0) {
      memset(control, 0, sizeof(control));
      msg.msg_control = control;
      msg.msg_controllen = sizeof(control);
      struct cmsghdr* cm = CMSG_FIRSTHDR(&msg);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int));
      memcpy(CMSG_DATA(cm), &attach_fd, sizeof(int));
    }
    ssize_t sent;
    do {
      sent = sendmsg(fd, &msg, MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
  }
  pthread_mutex_unlock(&g_send_lock);
  if (attach_fd >= 0) close(attach_fd);
}

static void send_showing(int fd, uint64_t gen, bool showing) {
  bool supports_fences = (p_tx_set_on_complete != NULL && p_stats_prev_release_fence != NULL);
  struct DisplayPacket pkt = {
      kDisplayShowing,
      showing ? 1u : 0u,
      supports_fences ? 1u : 0u,
      kDisplayVersion,
      0u,
  };
  send_packet(fd, gen, &pkt, -1);
}

static void on_tx_complete(void* context, ASurfaceTransactionStats* stats) {
  ReleaseContext* rc = (ReleaseContext*)context;
  if (!rc) return;
  int release_fd = -1;
  if (stats && rc->ctrl && p_stats_prev_release_fence) {
    release_fd = p_stats_prev_release_fence(stats, rc->ctrl);
  }
  if (rc->prev_seq != 0) {
    pthread_mutex_lock(&g_lock);
    int fd = g_client_fd;
    uint64_t gen = g_client_gen;
    pthread_mutex_unlock(&g_lock);
    if (fd >= 0 && gen == rc->client_gen) {
      struct DisplayPacket pkt = {
          kDisplayReleased,
          rc->prev_seq,
          (release_fd >= 0) ? kDisplayReleaseFence : 0u,
          0u,
          0u,
      };
      send_packet(fd, gen, &pkt, release_fd);
      release_fd = -1;
    }
  }
  if (release_fd >= 0) close(release_fd);
  free(rc);
}

static void apply_frame_rate_locked(ASurfaceTransaction* tx) {
  if (!g_ctrl || g_frame_rate <= 0.0f) return;
  if (p_tx_set_frame_rate) {
    p_tx_set_frame_rate(tx, g_ctrl, g_frame_rate, 0 /* DEFAULT */, 0 /* ONLY_IF_SEAMLESS */);
  } else if (p_tx_set_frame_rate_compat) {
    p_tx_set_frame_rate_compat(tx, g_ctrl, g_frame_rate, 0 /* DEFAULT */);
  }
}

static void flush_active_frame_locked(ASurfaceTransaction* tx, ASurfaceControl* ctrl) {
  if (!ctrl) return;
  p_tx_set_buffer(tx, ctrl, NULL, -1);
  p_tx_set_visibility(tx, ctrl, 0);
  if (g_active_seq != 0 && p_tx_set_on_complete && p_stats_prev_release_fence) {
    ReleaseContext* rc = (ReleaseContext*)calloc(1, sizeof(ReleaseContext));
    if (rc) {
      rc->client_gen = g_client_gen;
      rc->prev_seq = g_active_seq;
      rc->ctrl = ctrl;
      p_tx_set_on_complete(tx, rc, on_tx_complete);
    }
  }
  g_active_seq = 0;
}

static void present_frame(uint64_t id, uint32_t seq, uint32_t flags, int acquire_fence) {
  pthread_mutex_lock(&g_lock);
  ++g_frames;

  AHardwareBuffer* buf = NULL;
  uint32_t bw = 0;
  uint32_t bh = 0;
  for (int i = 0; i < kBuffers; ++i) {
    if (g_cache[i].id == id && g_cache[i].buffer != NULL) {
      buf = g_cache[i].buffer;
      bw = g_cache[i].width;
      bh = g_cache[i].height;
      g_cache[i].last_used = ++g_use_tick;
      AHardwareBuffer_acquire(buf);
      break;
    }
  }

  int fd = g_client_fd;
  uint64_t gen = g_client_gen;
  ASurfaceControl* ctrl = g_ctrl;
  bool can_show = g_sc_loaded && ctrl != NULL && buf != NULL && g_panel_on && g_width > 0 && g_height > 0;

  if (!can_show) {
    pthread_mutex_unlock(&g_lock);
    if (acquire_fence >= 0) close(acquire_fence);
    if (buf) AHardwareBuffer_release(buf);
    struct DisplayPacket pkt = {kDisplayReleased, seq, 0u, 0u, 0u};
    send_packet(fd, gen, &pkt, -1);
    return;
  }

  ASurfaceTransaction* tx = p_tx_create();
  if (!tx) {
    pthread_mutex_unlock(&g_lock);
    if (acquire_fence >= 0) close(acquire_fence);
    AHardwareBuffer_release(buf);
    struct DisplayPacket pkt = {kDisplayReleased, seq, 0u, 0u, 0u};
    send_packet(fd, gen, &pkt, -1);
    return;
  }

  ARect src = {0, 0, (int32_t)bw, (int32_t)bh};
  ARect dst = {(int32_t)g_left, (int32_t)g_top, (int32_t)(g_left + g_width), (int32_t)(g_top + g_height)};
  p_tx_set_buffer(tx, ctrl, buf, acquire_fence);
  p_tx_set_geometry(tx, ctrl, &src, &dst, 0);
  p_tx_set_visibility(tx, ctrl, 1);
  if (p_tx_set_alpha) p_tx_set_alpha(tx, ctrl, g_alpha);
  if (p_tx_set_z) p_tx_set_z(tx, ctrl, 1);
  apply_frame_rate_locked(tx);

  bool async_release = (flags & kDisplayReleaseFences) != 0 && p_tx_set_on_complete && p_stats_prev_release_fence;
  if (async_release) {
    ReleaseContext* rc = (ReleaseContext*)calloc(1, sizeof(ReleaseContext));
    if (rc) {
      rc->client_gen = gen;
      rc->prev_seq = g_active_seq;
      rc->ctrl = ctrl;
      p_tx_set_on_complete(tx, rc, on_tx_complete);
    }
    g_active_seq = seq;
  } else {
    g_active_seq = 0;
  }

  p_tx_apply(tx);
  p_tx_delete(tx);
  AHardwareBuffer_release(buf);
  pthread_mutex_unlock(&g_lock);

  if (!async_release) {
    struct DisplayPacket pkt = {kDisplayReleased, seq, 0u, 0u, 0u};
    send_packet(fd, gen, &pkt, -1);
  }
}

static void handle_client(int client, uint64_t gen) {
  pthread_mutex_lock(&g_lock);
  bool showing = (g_ctrl != NULL && g_panel_on);
  pthread_mutex_unlock(&g_lock);
  send_showing(client, gen, showing);

  for (;;) {
    struct DisplayPacket pkt;
    struct iovec iov = {&pkt, sizeof(pkt)};
    _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int) * 4)];
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);

    ssize_t n;
    do {
      n = recvmsg(client, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);

    int attached_fd = -1;
    for (struct cmsghdr* c = (n > 0) ? CMSG_FIRSTHDR(&msg) : NULL; c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
      for (size_t i = 0; i < count; ++i) {
        int fd;
        memcpy(&fd, CMSG_DATA(c) + i * sizeof(int), sizeof(fd));
        if (attached_fd < 0) attached_fd = fd;
        else close(fd);
      }
    }

    if (n != (ssize_t)sizeof(pkt) || (msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) {
      if (attached_fd >= 0) close(attached_fd);
      break;
    }

    if (pkt.magic == kDisplayBuffer) {
      if (attached_fd >= 0) close(attached_fd);
      AHardwareBuffer* buf = NULL;
      if (AHardwareBuffer_recvHandleFromUnixSocket(client, &buf) != 0 || !buf) {
        break;
      }
      uint64_t id = ((uint64_t)pkt.b << 32) | (uint64_t)pkt.a;
      uint32_t w = pkt.c;
      uint32_t h = pkt.d;
      cache_put(id, w, h, buf);
      uint64_t packed = ((uint64_t)w << 32) | (uint64_t)h;
      bool size_changed = false;
      pthread_mutex_lock(&g_lock);
      if (packed != 0 && g_frame_size != packed) {
        g_frame_size = packed;
        size_changed = true;
      }
      pthread_mutex_unlock(&g_lock);
      if (size_changed) notify_frame_size();
    } else if (pkt.magic == kDisplayFrame) {
      uint64_t id = ((uint64_t)pkt.b << 32) | (uint64_t)pkt.a;
      uint32_t seq = pkt.c;
      uint32_t flags = pkt.d;
      int fence = (flags & kDisplayAcquireFence) ? attached_fd : -1;
      if (!(flags & kDisplayAcquireFence) && attached_fd >= 0) close(attached_fd);
      present_frame(id, seq, flags, fence);
    } else {
      if (attached_fd >= 0) close(attached_fd);
    }
  }

  pthread_mutex_lock(&g_lock);
  if (g_ctrl && g_sc_loaded && g_active_seq != 0) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      flush_active_frame_locked(tx, g_ctrl);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  g_active_seq = 0;
  cache_clear_locked();
  pthread_mutex_lock(&g_send_lock);
  g_client_fd = -1;
  pthread_mutex_unlock(&g_send_lock);
  pthread_mutex_unlock(&g_lock);
}

static void* server_thread(void* arg) {
  (void)arg;
  int srv = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (srv < 0) {
    LOGW("socket failed: %s", strerror(errno));
    return NULL;
  }

  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  size_t name_len = strlen(IDROID_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IDROID_DISPLAY_LINK_NAME, name_len);
  socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

  if (bind(srv, (struct sockaddr*)&sa, len) != 0 || listen(srv, 4) != 0) {
    LOGW("bind/listen failed: %s", strerror(errno));
    close(srv);
    return NULL;
  }

  for (;;) {
    int client = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
    if (client < 0) {
      if (errno == EINTR) continue;
      LOGW("accept4 failed: %s", strerror(errno));
      break;
    }

    pthread_mutex_lock(&g_lock);
    pthread_mutex_lock(&g_send_lock);
    g_client_fd = client;
    uint64_t gen = ++g_client_gen;
    pthread_mutex_unlock(&g_send_lock);
    pthread_mutex_unlock(&g_lock);

    handle_client(client, gen);
    close(client);
  }

  close(srv);
  return NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
  (void)reserved;
  g_vm = vm;
  JNIEnv* env = NULL;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK || !env) return JNI_ERR;

  jclass local = (*env)->FindClass(env, "dev/idroid/panel/DisplayLink");
  if (!local) return JNI_ERR;
  g_cls = (jclass)(*env)->NewGlobalRef(env, local);
  (*env)->DeleteLocalRef(env, local);
  if (!g_cls) return JNI_ERR;

  g_on_frame_size = (*env)->GetStaticMethodID(env, g_cls, "onFrameSize", "()V");
  if (!g_on_frame_size) return JNI_ERR;

  load_surface_control();
  if (g_sc_loaded) {
    pthread_t th;
    if (pthread_create(&th, NULL, server_thread, NULL) == 0) {
      pthread_detach(th);
    }
  } else {
    LOGI("SurfaceControl unavailable on this Android version; DisplayLink inactive");
  }
  return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_dev_idroid_panel_DisplayLink_setSurface(JNIEnv* env, jclass clazz, jobject surface) {
  (void)clazz;
  if (!g_sc_loaded) return;

  ANativeWindow* next_win = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
  ASurfaceControl* next_ctrl = next_win ? p_ctrl_create(next_win, "idroid-panel") : NULL;

  pthread_mutex_lock(&g_lock);
  ASurfaceControl* old_ctrl = g_ctrl;
  ANativeWindow* old_win = g_window;
  if (old_ctrl) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      flush_active_frame_locked(tx, old_ctrl);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  g_ctrl = next_ctrl;
  g_window = next_win;
  if (g_ctrl) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      p_tx_set_visibility(tx, g_ctrl, g_panel_on ? 1 : 0);
      if (p_tx_set_alpha) p_tx_set_alpha(tx, g_ctrl, g_alpha);
      if (p_tx_set_z) p_tx_set_z(tx, g_ctrl, 1);
      apply_frame_rate_locked(tx);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  int fd = g_client_fd;
  uint64_t gen = g_client_gen;
  bool showing = (g_ctrl != NULL && g_panel_on);
  pthread_mutex_unlock(&g_lock);

  if (old_ctrl) p_ctrl_release(old_ctrl);
  if (old_win) ANativeWindow_release(old_win);
  if (fd >= 0) send_showing(fd, gen, showing);
}

JNIEXPORT void JNICALL
Java_dev_idroid_panel_DisplayLink_setFrameRate(JNIEnv* env, jclass clazz, jfloat hz) {
  (void)env;
  (void)clazz;
  if (!g_sc_loaded) return;
  pthread_mutex_lock(&g_lock);
  g_frame_rate = hz;
  if (g_ctrl) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      apply_frame_rate_locked(tx);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_idroid_panel_DisplayLink_setAlpha(JNIEnv* env, jclass clazz, jfloat alpha) {
  (void)env;
  (void)clazz;
  if (!g_sc_loaded || !p_tx_set_alpha) return;
  pthread_mutex_lock(&g_lock);
  g_alpha = alpha;
  if (g_ctrl) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      p_tx_set_alpha(tx, g_ctrl, g_alpha);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_idroid_panel_DisplayLink_setPerformanceMode(JNIEnv* env, jclass clazz, jint mode) {
  (void)env;
  (void)clazz;
  pthread_mutex_lock(&g_lock);
  g_perf_mode = mode;
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jlong JNICALL
Java_dev_idroid_panel_DisplayLink_frameCount(JNIEnv* env, jclass clazz) {
  (void)env;
  (void)clazz;
  pthread_mutex_lock(&g_lock);
  uint64_t f = g_frames;
  pthread_mutex_unlock(&g_lock);
  return (jlong)f;
}

JNIEXPORT jlong JNICALL
Java_dev_idroid_panel_DisplayLink_frameSizeNative(JNIEnv* env, jclass clazz) {
  (void)env;
  (void)clazz;
  pthread_mutex_lock(&g_lock);
  uint64_t sz = g_frame_size;
  pthread_mutex_unlock(&g_lock);
  return (jlong)sz;
}

JNIEXPORT void JNICALL
Java_dev_idroid_panel_DisplayLink_setPanel(JNIEnv* env, jclass clazz, jint left, jint top, jint width, jint height, jboolean on) {
  (void)env;
  (void)clazz;
  if (!g_sc_loaded) return;
  pthread_mutex_lock(&g_lock);
  bool prev_on = g_panel_on;
  g_left = left;
  g_top = top;
  g_width = width;
  g_height = height;
  g_panel_on = (on == JNI_TRUE);
  if (g_ctrl) {
    ASurfaceTransaction* tx = p_tx_create();
    if (tx) {
      p_tx_set_visibility(tx, g_ctrl, g_panel_on ? 1 : 0);
      p_tx_apply(tx);
      p_tx_delete(tx);
    }
  }
  int fd = g_client_fd;
  uint64_t gen = g_client_gen;
  bool changed = (prev_on != g_panel_on);
  bool showing = (g_ctrl != NULL && g_panel_on);
  pthread_mutex_unlock(&g_lock);
  if (changed && fd >= 0) send_showing(fd, gen, showing);
}

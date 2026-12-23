// Link-only audit, never run on a device. Does not create/import buffers.
#include <android/hardware_buffer.h>
#include "im2d_type.h"
#ifdef AUDIT_AHB
// Declaration-only ABI test. These are the SDK's C++ signatures (im2d_expand.h).
// Do not provide fake definitions or AOSP platform headers.
extern rga_buffer_handle_t importbuffer_AHardwareBuffer(AHardwareBuffer*);
extern rga_buffer_t wrapbuffer_AHardwareBuffer(AHardwareBuffer*);
extern "C" rga_buffer_handle_t audit_import(AHardwareBuffer* buffer) { return importbuffer_AHardwareBuffer(buffer); }
extern "C" rga_buffer_t audit_wrap(AHardwareBuffer* buffer) { return wrapbuffer_AHardwareBuffer(buffer); }
#else
#ifdef AUDIT_OFFICIAL_HEADER
#include "im2d_expand.h"
#endif
#include "im2d_buffer.h"
extern "C" rga_buffer_handle_t audit_fd(int fd,int n) { return importbuffer_fd(fd,n); }
#endif


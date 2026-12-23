// Compile/link only. No ImageReader, codec, driver or device is opened.
#include <android/hardware_buffer.h>
#include <media/NdkImage.h>
extern "C" media_status_t audit_aimage_handle(const AImage *image, AHardwareBuffer **out) {
    return AImage_getHardwareBuffer(image,out);
}


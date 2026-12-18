#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>

// Resets the USB port of the device behind fd (from
// UsbDeviceConnection.getFileDescriptor()), as if it were unplugged and
// plugged in again. Returns 0 or a negative errno.
JNIEXPORT jint JNICALL
Java_dev_bessems_usbserial_UsbSerialPortAdapter_nativeResetDevice(JNIEnv *env, jclass cls, jint fd) {
    (void) env;
    (void) cls;
    int result = ioctl(fd, USBDEVFS_RESET, 0);
    return result < 0 ? -errno : result;
}

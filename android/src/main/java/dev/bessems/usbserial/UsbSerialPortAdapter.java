package dev.bessems.usbserial;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;

import com.felhr.usbserial.UsbSerialDevice;
import com.felhr.usbserial.UsbSerialInterface;

import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.MethodChannel.MethodCallHandler;
import io.flutter.plugin.common.MethodChannel.Result;
import io.flutter.plugin.common.BinaryMessenger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UsbSerialPortAdapter implements MethodCallHandler, EventChannel.StreamHandler {

    private final String TAG = UsbSerialPortAdapter.class.getSimpleName();

    private int m_InterfaceId;
    private UsbDeviceConnection m_Connection;
    private UsbSerialDevice m_SerialDevice;
    private BinaryMessenger m_Messenger;
    private String m_MethodChannelName;
    private EventChannel.EventSink m_EventSink;
    private Handler m_handler;
    private UsbDevice m_Device;

    // Software flow control for writeFlowControlled: the device sends XOFF when
    // its buffer fills and XON when it takes data again.
    private static final byte XON = 0x11;
    private static final byte XOFF = 0x13;
    private final Object m_FlowLock = new Object();
    private boolean m_Paused = false;
    private volatile boolean m_Closed = false;
    private ExecutorService m_Writer;

    static {
        System.loadLibrary("usbserial_reset");
    }

    private static native int nativeResetDevice(int fd);

    UsbSerialPortAdapter(BinaryMessenger messenger, int interfaceId, UsbDevice device, UsbDeviceConnection connection, UsbSerialDevice serialDevice) {
        m_Messenger = messenger;
        m_Device = device;
        m_InterfaceId = interfaceId;
        m_Connection = connection;
        m_SerialDevice = serialDevice;
        m_MethodChannelName = "usb_serial/UsbSerialPortAdapter/" + String.valueOf(interfaceId);
        m_handler = new Handler(Looper.getMainLooper());
        final MethodChannel channel = new MethodChannel(m_Messenger, m_MethodChannelName);
        channel.setMethodCallHandler(this);
        final EventChannel eventChannel = new EventChannel(m_Messenger, m_MethodChannelName + "/stream");
        eventChannel.setStreamHandler(this);
    }

    String getMethodChannelName() {
        return m_MethodChannelName;
    }

    private void setPortParameters(int baudRate, int dataBits, int stopBits, int parity) {
        m_SerialDevice.setBaudRate(baudRate);
        m_SerialDevice.setDataBits(dataBits);
        m_SerialDevice.setStopBits(stopBits);
        m_SerialDevice.setParity(parity);
    }

    private void setFlowControl( int flowControl ) {
        m_SerialDevice.setFlowControl(flowControl);
    }

    private UsbSerialInterface.UsbReadCallback mCallback = new UsbSerialInterface.UsbReadCallback() {

        @Override
        public void onReceivedData(byte[] arg0)
        {
            trackFlowControl(arg0);
            if ( m_EventSink != null ) {
                m_handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if ( m_EventSink != null ) {
                            m_EventSink.success(arg0);
                        }
                    }
                });
            }
        }

    };

    private void trackFlowControl(byte[] data) {
        if (data == null) return;
        synchronized (m_FlowLock) {
            for (byte b : data) {
                if (b == XOFF) {
                    m_Paused = true;
                } else if (b == XON) {
                    m_Paused = false;
                }
            }
            if (!m_Paused) m_FlowLock.notifyAll();
        }
    }

    private UsbEndpoint findBulkOut() {
        if (m_Device == null) return null;
        UsbEndpoint fallback = null;
        for (int i = 0; i < m_Device.getInterfaceCount(); i++) {
            UsbInterface iface = m_Device.getInterface(i);
            for (int j = 0; j < iface.getEndpointCount(); j++) {
                UsbEndpoint ep = iface.getEndpoint(j);
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA) return ep;
                    if (fallback == null) fallback = ep;
                }
            }
        }
        return fallback;
    }

    // Writes data in chunks straight to the bulk OUT endpoint and holds back
    // while the device has sent XOFF. Completes once the device took every byte.
    private void writeFlowControlled(final byte[] data, final int chunkSize, final Result result) {
        final UsbEndpoint out = findBulkOut();
        if (out == null) {
            result.error(TAG, "No bulk OUT endpoint.", null);
            return;
        }
        if (m_Writer == null) m_Writer = Executors.newSingleThreadExecutor();
        m_Writer.execute(new Runnable() {
            @Override
            public void run() {
                int offset = 0;
                String error = null;
                try {
                    while (offset < data.length) {
                        synchronized (m_FlowLock) {
                            while (m_Paused && !m_Closed) m_FlowLock.wait();
                        }
                        if (m_Closed) {
                            error = "Port closed.";
                            break;
                        }
                        int length = Math.min(chunkSize, data.length - offset);
                        byte[] chunk = java.util.Arrays.copyOfRange(data, offset, offset + length);
                        int n = m_Connection.bulkTransfer(out, chunk, length, 0);
                        if (n < 0) {
                            error = "Bulk transfer failed.";
                            break;
                        }
                        offset += n;
                    }
                } catch (InterruptedException e) {
                    error = "Interrupted.";
                }
                final String failure = error;
                final int written = offset;
                m_handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (failure == null) {
                            result.success(written);
                        } else {
                            result.error(TAG, failure, written);
                        }
                    }
                });
            }
        });
    }

    private Boolean open() {
        m_Closed = false;
        synchronized (m_FlowLock) {
            m_Paused = false;
        }
        if ( m_SerialDevice.open() ) {
            m_SerialDevice.read(mCallback);
            return true;
        } else {
            return false;
        }
    }

    private Boolean close() {
        m_Closed = true;
        synchronized (m_FlowLock) {
            m_FlowLock.notifyAll();
        }
        m_SerialDevice.close();
        return true;
    }

    private void write( byte[] data ) {
        m_SerialDevice.write(data);
    }

    // return true if the object is to be kept, false if it is to be destroyed.
    public void onMethodCall(MethodCall call, Result result) {

        switch (call.method) {
            case "close":
                result.success(close());
                break;
            case "open":
                result.success(open());
                break;
            case "write":
                write((byte[])call.argument("data"));
                result.success(true);
                break;
            case "resetDevice":
                // Re-enumerates the device; this port is useless afterwards.
                result.success(nativeResetDevice(m_Connection.getFileDescriptor()));
                break;
            case "writeFlowControlled": {
                Integer chunkSize = call.argument("chunkSize");
                writeFlowControlled((byte[])call.argument("data"), chunkSize == null ? 4096 : chunkSize, result);
                break;
            }

            case "setPortParameters":
                setPortParameters((int) call.argument("baudRate"), (int) call.argument("dataBits"),
                        (int) call.argument("stopBits"), (int) call.argument("parity"));
                result.success(null);
                break;

            case "setFlowControl":
                setFlowControl((int) call.argument("flowControl"));
                result.success(null);
                break;

            case "setDTR": {
                boolean v = call.argument("value");
                m_SerialDevice.setDTR(v);
                if (v == true) {
                    Log.e(TAG, "set DTR to true");
                } else {
                    Log.e(TAG, "set DTR to false");
                }
                result.success(null);
                break;
            }
            case "setRTS": {
                boolean v = call.argument("value");
                m_SerialDevice.setRTS(v);
                result.success(null);
                break;
            }

            default:
                result.notImplemented();
        }
    }

    @Override
    public void onListen(Object o, EventChannel.EventSink eventSink) {
        m_EventSink = eventSink;

    }

    @Override
    public void onCancel(Object o) {
        m_EventSink = null;

    }




}
package com.gen5w.autolock;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelUuid;
import android.os.SystemClock;
import dalvik.system.PathClassLoader;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/**
 * Background bridge service that verifies the vehicle's live IBCMService AIDL interface
 * by reflection (never hardcoding transaction numbers), registers a real concrete subclass
 * of the car's own IBCMListener$Stub (so Hyundai/Mobis's generated Stub.onTransact handles
 * every callback's inout/out Parcel marshaling safely), and keeps door/lock/ignition and
 * Bluetooth state updated in /data/nemesis/autolock/.
 */
public class AutoLockBridgeService extends Service {
    public static final String BASE_DIR = "/data/nemesis/autolock";
    public static final String FILE_DOOR = BASE_DIR + "/door_state";
    public static final String FILE_LOCK_STATE = BASE_DIR + "/lock_state";
    public static final String FILE_IGN_STATE = BASE_DIR + "/ign_state";
    public static final String FILE_BCM_TX = BASE_DIR + "/bcm_tx";
    public static final String FILE_BT_CONN = BASE_DIR + "/bt_connected";
    public static final String FILE_LOG = BASE_DIR + "/autolock.log";

    private static final String BCM_SERVICE_NAME = "com.hkmc.micom.bcm";
    private static final String BCM_IFACE = "com.hkmc.bcm.IBCMService";
    private static final String BCM_STUB = "com.hkmc.bcm.IBCMService$Stub";
    private static final String BCM_LISTENER_IFACE = "com.hkmc.bcm.IBCMListener";
    private static final String BCM_LISTENER_STUB = "com.hkmc.bcm.IBCMListener$Stub";

    private static final int PROFILE_PBAP = 6;
    private static final int PROFILE_MAP = 9;
    private static final int PROFILE_A2DP_SINK = 11;
    private static final int PROFILE_HEADSET_CLIENT = 16;
    private static final int PROFILE_PBAP_CLIENT = 17;
    private static final int PROFILE_MAP_CLIENT = 18;

    private IBinder bcmService;
    private Object bcmListenerObj;
    private Binder bcmToken;
    private IBinder.DeathRecipient bcmDeathRecipient;
    private boolean bcmVerified = false;
    private int txRegister = -1;
    private int txUnregister = -1;
    private int txLockDoor = -1;
    private int txGetIgn = -1;
    private int cbDoorAll = -1;
    private int cbIgnChanged = -1;
    private ClassLoader bcmClassLoader = null;
    private Class<?> bcmListenerIface = null;
    private Class<?> bcmListenerStub = null;
    private Object bcmProxy = null;
    private Method registerMethod = null;
    private Method unregisterMethod = null;
    private Method getIgnMethod = null;
    private boolean ignPollDenied = false;

    private static int lastAnyCabinOpen = -1;
    private static int lastTrunkOpen = -1;
    private static int cabinEventSeq = 0;
    private static int allDoorEventSeq = 0;
    private static String lastErrMsg = "";
    private static long lastErrTimeMs = 0L;

    private final Handler handler = new Handler();
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (bcmListenerObj == null || bcmService == null || !bcmService.isBinderAlive()) {
                bcmListenerObj = null;
                bcmService = null;
                bcmProxy = null;
                bcmVerified = false;
                registerBcmListener();
            } else if (bcmVerified) {
                if (!new File(FILE_BCM_TX).exists()) {
                    writeVerifiedBcmTx();
                }
                pollIgnFromApp();
            }
            updateBluetoothState();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        registerBcmListener();
        handler.post(pollRunnable);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (bcmListenerObj == null || bcmService == null || !bcmService.isBinderAlive()) {
            bcmListenerObj = null;
            bcmService = null;
            bcmProxy = null;
            bcmVerified = false;
            registerBcmListener();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(pollRunnable);
        unregisterBcmListener();
        super.onDestroy();
    }

    private static String readBootId() {
        File f = new File("/proc/sys/kernel/random/boot_id");
        if (f.exists()) {
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String line = br.readLine();
                if (line != null && !line.trim().isEmpty()) {
                    return line.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return "boot_" + ((System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60000L);
    }

    private static ClassLoader getBcmClassLoader() {
        ClassLoader base = AutoLockBridgeService.class.getClassLoader();
        try {
            Class.forName(BCM_STUB, false, base);
            return base;
        } catch (Throwable ignored) {
        }
        File autoJar = new File("/system/framework/automotive.jar");
        if (autoJar.exists()) {
            try {
                ClassLoader pcl = new PathClassLoader(autoJar.getAbsolutePath(), base);
                Class.forName(BCM_STUB, false, pcl);
                return pcl;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static int resolveMethodTx(Class<?> ifaceCls, Class<?> stubCls, String methodName,
            Class<?>[] expectedParams, Class<?>[] allowedReturns) throws Exception {
        Method m = ifaceCls.getDeclaredMethod(methodName, expectedParams);
        if (allowedReturns != null && allowedReturns.length > 0) {
            Class<?> ret = m.getReturnType();
            boolean okRet = false;
            for (Class<?> c : allowedReturns) {
                if (ret == c) {
                    okRet = true;
                    break;
                }
            }
            if (!okRet) {
                throw new NoSuchMethodException(methodName + " unexpected return " + ret.getName());
            }
        }
        Field f = stubCls.getDeclaredField("TRANSACTION_" + methodName);
        f.setAccessible(true);
        int code = f.getInt(null);
        if (code < IBinder.FIRST_CALL_TRANSACTION) {
            throw new IllegalStateException("Invalid tx code for " + methodName + ": " + code);
        }
        return code;
    }

    private static int tryResolveMethodTx(Class<?> ifaceCls, Class<?> stubCls, String methodName,
            Class<?>[] expectedParams, Class<?>[] allowedReturns) {
        try {
            return resolveMethodTx(ifaceCls, stubCls, methodName, expectedParams, allowedReturns);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void writeVerifiedBcmTx() {
        String content = "ok=1\n"
                + "boot_id=" + readBootId() + "\n"
                + "fp=" + (Build.FINGERPRINT != null ? Build.FINGERPRINT : "") + "\n"
                + "iface=" + BCM_IFACE + "\n"
                + "tx_register=" + txRegister + "\n"
                + "tx_unregister=" + txUnregister + "\n"
                + "tx_lock=" + txLockDoor + "\n"
                + "tx_ign=" + txGetIgn + "\n"
                + "cb_door_all=" + cbDoorAll + "\n"
                + "cb_ign=" + cbIgnChanged + "\n";
        writeString(FILE_BCM_TX, content);
    }

    /** Called by the dynamically generated IBCMListener$Stub subclass. */
    public static synchronized void onBcmDoorAllStateChanged(
            int drvUnlock, int pasUnlock, int rlUnlock, int rrUnlock,
            int drvOpen, int pasOpen, int rlOpen, int rrOpen,
            int trunkOpen, int hoodState) {
        try {
            int allLocked = (drvUnlock == 0 && pasUnlock == 0
                    && rlUnlock == 0 && rrUnlock == 0) ? 1 : 0;
            int anyCabinOpen = (drvOpen == 1 || pasOpen == 1 || rlOpen == 1 || rrOpen == 1) ? 1 : 0;
            int allCabinClosed = (anyCabinOpen == 0) ? 1 : 0;
            if (lastAnyCabinOpen != -1) {
                if (anyCabinOpen != lastAnyCabinOpen) {
                    cabinEventSeq++;
                    allDoorEventSeq++;
                } else if (trunkOpen != lastTrunkOpen) {
                    allDoorEventSeq++;
                }
            }
            lastAnyCabinOpen = anyCabinOpen;
            lastTrunkOpen = trunkOpen;
            writeString(FILE_DOOR, anyCabinOpen + " " + allCabinClosed + " "
                    + trunkOpen + " " + cabinEventSeq + " " + allDoorEventSeq + "\n");
            writeString(FILE_LOCK_STATE, allLocked + " " + drvUnlock + " " + pasUnlock
                    + " " + rlUnlock + " " + rrUnlock + "\n");
        } catch (Throwable t) {
            appendLogThrottled("BCM_DOOR_CB_ERR: " + t.getMessage());
        }
    }

    /** Called by the dynamically generated IBCMListener$Stub subclass. */
    public static synchronized void onBcmIgnitionChanged(int ignVal) {
        try {
            if (ignVal == 0 || ignVal == 1) {
                writeIgnStateStatic(ignVal, "cb");
            }
        } catch (Throwable t) {
            appendLogThrottled("BCM_IGN_CB_ERR: " + t.getMessage());
        }
    }

    private void recordBcmVerifyFailure(String reason) {
        bcmVerified = false;
        bcmProxy = null;
        bcmClassLoader = null;
        bcmListenerIface = null;
        bcmListenerStub = null;
        registerMethod = null;
        unregisterMethod = null;
        getIgnMethod = null;
        txRegister = -1;
        txUnregister = -1;
        txLockDoor = -1;
        txGetIgn = -1;
        cbDoorAll = -1;
        cbIgnChanged = -1;
        String clean = reason == null ? "unknown" : reason.replace('\n', ' ').replace('\r', ' ');
        String content = "ok=0\n"
                + "boot_id=" + readBootId() + "\n"
                + "fp=" + (Build.FINGERPRINT != null ? Build.FINGERPRINT : "") + "\n"
                + "reason=" + clean + "\n";
        writeString(FILE_BCM_TX, content);
        appendLogThrottled("BCM_VERIFY_FAIL: " + clean);
    }

    private boolean resolveAndVerifyBcm(IBinder binder) {
        try {
            // 1. Live INTERFACE_TRANSACTION check against com.hkmc.micom.bcm
            String desc = binder.getInterfaceDescriptor();
            if (!BCM_IFACE.equals(desc)) {
                recordBcmVerifyFailure("Unexpected interface descriptor: " + desc);
                return false;
            }

            // 2. Load IBCMService / IBCMListener & their AIDL Stubs from the car's own framework
            ClassLoader cl = getBcmClassLoader();
            if (cl == null) {
                recordBcmVerifyFailure("Missing " + BCM_STUB + " in framework");
                return false;
            }
            Class<?> svcIface = Class.forName(BCM_IFACE, false, cl);
            Class<?> svcStub = Class.forName(BCM_STUB, false, cl);
            Class<?> listenerIface = Class.forName(BCM_LISTENER_IFACE, false, cl);
            Class<?> listenerStub = Class.forName(BCM_LISTENER_STUB, false, cl);

            // 3. Verify exact method signatures & resolve TRANSACTION_* constants dynamically
            Class<?>[] tenInts = {
                int.class, int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, int.class
            };
            int rReg = resolveMethodTx(svcIface, svcStub, "registerBCMListener",
                    new Class<?>[]{listenerIface, IBinder.class}, null);
            int rUnreg = resolveMethodTx(svcIface, svcStub, "unregisterBCMListener",
                    new Class<?>[]{listenerIface, IBinder.class}, null);
            int rLock = resolveMethodTx(svcIface, svcStub, "lockDoor",
                    new Class<?>[]{boolean.class}, null);
            int rIgn = resolveMethodTx(svcIface, svcStub, "getIGNStatus",
                    new Class<?>[0], new Class<?>[]{int.class, boolean.class});
            int rCbDoor = resolveMethodTx(listenerIface, listenerStub, "onDoorAllStateChanged",
                    tenInts, null);
            int rCbIgn = tryResolveMethodTx(listenerIface, listenerStub, "onIgnitionChanged",
                    new Class<?>[]{int.class}, null);

            Object proxy = svcStub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            Method regM = svcIface.getDeclaredMethod("registerBCMListener", listenerIface, IBinder.class);
            Method unregM = svcIface.getDeclaredMethod("unregisterBCMListener", listenerIface, IBinder.class);
            Method ignM = svcIface.getDeclaredMethod("getIGNStatus");

            txRegister = rReg;
            txUnregister = rUnreg;
            txLockDoor = rLock;
            txGetIgn = rIgn;
            cbDoorAll = rCbDoor;
            cbIgnChanged = rCbIgn;
            bcmClassLoader = cl;
            bcmListenerIface = listenerIface;
            bcmListenerStub = listenerStub;
            bcmProxy = proxy;
            registerMethod = regM;
            unregisterMethod = unregM;
            getIgnMethod = ignM;
            ignPollDenied = false;
            return true;
        } catch (Throwable t) {
            recordBcmVerifyFailure(t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private static void writeIgnStateStatic(int ignVal, String src) {
        long nowSec = System.currentTimeMillis() / 1000L;
        writeString(FILE_IGN_STATE, ignVal + " " + nowSec + " " + src + " " + readBootId() + "\n");
    }

    private void pollIgnFromApp() {
        if (ignPollDenied || !bcmVerified || bcmProxy == null || getIgnMethod == null) {
            return;
        }
        try {
            Object res = getIgnMethod.invoke(bcmProxy);
            if (res instanceof Integer) {
                int v = ((Integer) res).intValue();
                if (v == 0 || v == 1) {
                    writeIgnStateStatic(v, "poll");
                }
            } else if (res instanceof Boolean) {
                writeIgnStateStatic(((Boolean) res).booleanValue() ? 1 : 0, "poll");
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            if (cause instanceof SecurityException) {
                ignPollDenied = true;
                appendLogThrottled("BRIDGE_SVC: getIGNStatus denied for app UID; using callback/daemon fallback");
            }
        }
    }

    private void registerBcmListener() {
        if (bcmListenerObj != null) return;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            bcmService = (IBinder) sm.getMethod("getService", String.class)
                    .invoke(null, BCM_SERVICE_NAME);
            if (bcmService == null) {
                return;
            }
            // Fail closed: never register unless interface descriptor, method signatures,
            // TRANSACTION_* codes, and real IBCMListener$Stub subclass all verify cleanly.
            if (!resolveAndVerifyBcm(bcmService)) {
                bcmService = null;
                return;
            }

            // Generate & instantiate a real concrete subclass of the car's own IBCMListener$Stub
            // so Hyundai/Mobis's generated Stub.onTransact() handles every inout/out Parcel safely.
            Object listenerInstance = BcmStubDexGenerator.createListener(
                    this, bcmClassLoader, bcmListenerIface, bcmListenerStub);
            bcmToken = new Binder();

            bcmDeathRecipient = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    handler.post(() -> {
                        bcmListenerObj = null;
                        bcmService = null;
                        bcmProxy = null;
                        bcmVerified = false;
                        appendLogThrottled("BRIDGE_SVC: BCM binder died; scheduling reconnect");
                    });
                }
            };
            try {
                bcmService.linkToDeath(bcmDeathRecipient, 0);
            } catch (Throwable ignored) {
            }

            registerMethod.invoke(bcmProxy, listenerInstance, bcmToken);
            bcmListenerObj = listenerInstance;
            bcmVerified = true;
            writeVerifiedBcmTx();
            appendLog("BRIDGE_SVC: BCM verified & Stub listener registered (reg=" + txRegister
                    + ", unreg=" + txUnregister + ", lock=" + txLockDoor + ", ign=" + txGetIgn
                    + ", cbDoor=" + cbDoorAll + ", cbIgn=" + cbIgnChanged + ")");
            pollIgnFromApp();
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            recordBcmVerifyFailure("Stub listener init failed: "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            bcmListenerObj = null;
            bcmService = null;
        }
    }

    private void unregisterBcmListener() {
        if (bcmService == null || bcmListenerObj == null) return;
        try {
            if (bcmDeathRecipient != null) {
                bcmService.unlinkToDeath(bcmDeathRecipient, 0);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (bcmProxy != null && unregisterMethod != null) {
                unregisterMethod.invoke(bcmProxy, bcmListenerObj, bcmToken);
            }
        } catch (Throwable ignored) {
        } finally {
            bcmListenerObj = null;
        }
    }

    private static boolean isProfileConnected(BluetoothAdapter ba, int profile) {
        try {
            return ba.getProfileConnectionState(profile) == BluetoothProfile.STATE_CONNECTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isPhoneDevice(BluetoothDevice dev) {
        try {
            BluetoothClass btClass = dev.getBluetoothClass();
            if (btClass != null
                    && btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            ParcelUuid[] uuids = dev.getUuids();
            if (uuids != null) {
                for (ParcelUuid pu : uuids) {
                    if (pu == null || pu.getUuid() == null) continue;
                    String u = pu.getUuid().toString().toLowerCase(Locale.US);
                    if (u.startsWith("0000111f-") // HFP Audio Gateway (phone)
                            || u.startsWith("00001112-") // HSP Audio Gateway (phone)
                            || u.startsWith("0000110a-") // A2DP Audio Source (phone)
                            || u.startsWith("0000112f-") // PBAP PSE (contacts)
                            || u.startsWith("00001132-")) { // MAP MAS (messages)
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isValidBtAddress(String addr) {
        if (addr == null) return false;
        String s = addr.trim();
        if (s.length() < 11) return false;
        if ("00:00:00:00:00:00".equals(s)) return false;
        if ("null".equalsIgnoreCase(s) || "none".equalsIgnoreCase(s)) return false;
        return s.indexOf(':') > 0;
    }

    private static String getConnectedHfpAddr(BluetoothAdapter ba) {
        try {
            Method m = BluetoothAdapter.class.getMethod("getConnectedHfpAddr");
            Object res = m.invoke(ba);
            if (res instanceof String) {
                return (String) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int getAdapterConnectionState(BluetoothAdapter ba) {
        try {
            Method m = BluetoothAdapter.class.getMethod("getConnectionState");
            Object res = m.invoke(ba);
            if (res instanceof Integer) {
                return ((Integer) res).intValue();
            }
        } catch (Throwable ignored) {
        }
        return BluetoothAdapter.STATE_DISCONNECTED;
    }

    private static Boolean invokeBoolMethod(BluetoothDevice dev, Method m) {
        if (m == null) return null;
        try {
            Object res = m.invoke(dev);
            if (res instanceof Boolean) {
                return (Boolean) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static boolean isBluetoothPhoneConnected() {
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba == null || !ba.isEnabled()) {
                return false;
            }
            // 1. Gen5W / Broadcom direct HFP phone address check (works even when A2DP is disabled).
            if (isValidBtAddress(getConnectedHfpAddr(ba))) {
                return true;
            }
            // 2. Guard each profile query individually: Android 4.4 may throw or return 0
            // for profile IDs not reported by getProfileConnectionState() on API 19.
            int[] profiles = {
                BluetoothProfile.HEADSET,
                BluetoothProfile.A2DP,
                PROFILE_PBAP,
                PROFILE_MAP,
                PROFILE_A2DP_SINK,
                PROFILE_HEADSET_CLIENT,
                PROFILE_PBAP_CLIENT,
                PROFILE_MAP_CLIENT
            };
            for (int p : profiles) {
                if (isProfileConnected(ba, p)) {
                    return true;
                }
            }
            // 3. Check live ACL connection on bonded phone devices using both Gen5W/Broadcom's
            // BluetoothDevice.getAclState() and standard AOSP BluetoothDevice.isConnected().
            int bondedPhones = 0;
            int bondedNonPhones = 0;
            boolean aclCheckSupported = false;
            Set<BluetoothDevice> bonded = ba.getBondedDevices();
            if (bonded != null && !bonded.isEmpty()) {
                Method getAclStateMethod = null;
                Method isConnMethod = null;
                try {
                    getAclStateMethod = BluetoothDevice.class.getMethod("getAclState");
                } catch (Throwable ignored) {
                }
                try {
                    isConnMethod = BluetoothDevice.class.getMethod("isConnected");
                } catch (Throwable ignored) {
                }
                for (BluetoothDevice dev : bonded) {
                    if (!isPhoneDevice(dev)) {
                        bondedNonPhones++;
                        continue;
                    }
                    bondedPhones++;
                    Boolean acl = invokeBoolMethod(dev, getAclStateMethod);
                    if (acl != null) {
                        aclCheckSupported = true;
                        if (Boolean.TRUE.equals(acl)) {
                            return true;
                        }
                    }
                    Boolean conn = invokeBoolMethod(dev, isConnMethod);
                    if (conn != null) {
                        aclCheckSupported = true;
                        if (Boolean.TRUE.equals(conn)) {
                            return true;
                        }
                    }
                }
            }
            // 4. Adapter-level STATE_CONNECTED fallback when only phones are bonded (or per-device
            // ACL reflection is unavailable), avoiding false positives from non-phone accessories.
            if (bondedPhones > 0 && (bondedNonPhones == 0 || !aclCheckSupported)) {
                if (getAdapterConnectionState(ba) == BluetoothAdapter.STATE_CONNECTED) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void updateBluetoothState() {
        writeString(FILE_BT_CONN, isBluetoothPhoneConnected() ? "1" : "0");
    }

    private static void writeString(String path, String content) {
        File target = new File(path);
        File tmp = new File(path + ".tmp");
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (FileWriter fw = new FileWriter(tmp, false)) {
                fw.write(content);
            }
            tmp.setReadable(true, false);
            tmp.setWritable(true, false);
            if (tmp.renameTo(target)) {
                target.setReadable(true, false);
                target.setWritable(true, false);
                return;
            }
            tmp.delete();
        } catch (Throwable ignored) {
        }
        try (FileWriter fw = new FileWriter(target, false)) {
            fw.write(content);
            target.setReadable(true, false);
            target.setWritable(true, false);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void appendLogThrottled(String msg) {
        long now = System.currentTimeMillis();
        if (msg.equals(lastErrMsg) && (now - lastErrTimeMs) < 60000L) {
            return;
        }
        lastErrMsg = msg;
        lastErrTimeMs = now;
        appendLog(msg);
    }

    private static synchronized void appendLog(String msg) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + msg + "\n";
        try (FileWriter fw = new FileWriter(FILE_LOG, true)) {
            fw.write(line);
        } catch (Throwable ignored) {
        }
    }
}

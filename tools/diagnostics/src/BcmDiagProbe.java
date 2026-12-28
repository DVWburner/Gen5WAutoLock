import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.os.IBinder;
import android.os.Looper;
import dalvik.system.DexFile;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 100% read-only Dalvik/KitKat (API 19) BCM & door-lock diagnostic probe executed via
 * app_process/dalvikvm by bcm_diag.sh. Never registers any Binder listener and never
 * invokes lockDoor or any actuator method.
 */
public class BcmDiagProbe {
    private static final String[] TARGET_SVCS = {
        "com.hkmc.micom.bcm",
        "com.hkmc.micom.usm",
        "com.hkmc.micom.hscanmicomservice",
        "com.hkmc.micom.micomdata",
        "com.hkmc.micom.tmu",
        "com.hkmc.micom.system",
        "com.hkmc.micom.power",
        "com.hkmc.micom.vehicleoption",
        "com.hkmc.micom.cluster"
    };

    private static ClassLoader getFrameworkClassLoader() {
        ClassLoader base = BcmDiagProbe.class.getClassLoader();
        try {
            Class.forName("com.hkmc.bcm.IBCMService$Stub", false, base);
            return base;
        } catch (Throwable ignored) {
        }
        File autoJar = new File("/system/framework/automotive.jar");
        if (autoJar.exists()) {
            try {
                return new PathClassLoader(autoJar.getAbsolutePath(), base);
            } catch (Throwable ignored) {
            }
        }
        return base;
    }

    private static String shortType(Class<?> c) {
        if (c.isArray()) return shortType(c.getComponentType()) + "[]";
        String n = c.getName();
        int idx = n.lastIndexOf('.');
        return idx >= 0 ? n.substring(idx + 1) : n;
    }

    private static String fmtMethod(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(shortType(m.getReturnType())).append(' ').append(m.getName()).append('(');
        Class<?>[] pts = m.getParameterTypes();
        for (int i = 0; i < pts.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(shortType(pts[i]));
        }
        sb.append(')');
        return sb.toString();
    }

    private static Map<String, Integer> getTxMap(ClassLoader cl, String ifaceDesc) {
        Map<String, Integer> map = new HashMap<>();
        try {
            Class<?> stub = Class.forName(ifaceDesc + "$Stub", false, cl);
            for (Field f : stub.getDeclaredFields()) {
                String fn = f.getName();
                if (fn.startsWith("TRANSACTION_") && f.getType() == int.class) {
                    f.setAccessible(true);
                    map.put(fn.substring("TRANSACTION_".length()), f.getInt(null));
                }
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    private static void dumpInterface(ClassLoader cl, String label, String ifaceDesc) {
        System.out.println("--- Interface: " + label + " [" + ifaceDesc + "] ---");
        Map<String, Integer> txMap = getTxMap(cl, ifaceDesc);
        try {
            Class<?> iface = Class.forName(ifaceDesc, false, cl);
            Method[] methods = iface.getDeclaredMethods();
            Arrays.sort(methods, new Comparator<Method>() {
                @Override
                public int compare(Method a, Method b) {
                    Integer ca = txMap.get(a.getName());
                    Integer cb = txMap.get(b.getName());
                    int ia = ca != null ? ca : 9999;
                    int ib = cb != null ? cb : 9999;
                    if (ia != ib) return Integer.compare(ia, ib);
                    return a.getName().compareTo(b.getName());
                }
            });
            for (Method m : methods) {
                Integer tx = txMap.get(m.getName());
                System.out.println("  [tx=" + (tx != null ? tx : "?") + "] " + fmtMethod(m));
            }
        } catch (Throwable t) {
            System.out.println("  <unable to inspect " + ifaceDesc + ": "
                    + t.getClass().getSimpleName() + ": " + t.getMessage() + ">");
        }
    }

    private static boolean isSafeGetter(Method m) {
        if (m.getParameterTypes().length != 0) return false;
        if (m.getReturnType() == void.class) return false;
        String n = m.getName();
        if (!(n.startsWith("get") || n.startsWith("is") || n.startsWith("has"))) return false;
        String l = n.toLowerCase(Locale.US);
        return !(l.contains("lockdoor") || l.contains("unlock") || l.contains("reboot")
                || l.contains("reset") || l.contains("power") || l.contains("sleep")
                || l.contains("clear") || l.contains("delete") || l.contains("factory"));
    }

    private static String fmtVal(Object v) {
        if (v == null) return "null";
        if (v instanceof int[]) return Arrays.toString((int[]) v);
        if (v instanceof byte[]) return "byte[" + ((byte[]) v).length + "]";
        if (v instanceof Object[]) return Arrays.toString((Object[]) v);
        return String.valueOf(v);
    }

    private static boolean isVehicleLockOrIgnMethod(String name) {
        String l = name.toLowerCase(Locale.US);
        return l.contains("door") || l.contains("lock") || l.contains("ign")
                || l.contains("acc") || l.contains("trunk") || l.contains("hatch")
                || l.contains("tailgate") || l.contains("hood") || l.contains("key")
                || l.contains("fob") || l.contains("smk") || l.contains("bcm")
                || l.contains("remote") || l.contains("rke");
    }

    private static boolean hasMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            cls.getMethod(name, params);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void main(String[] args) {
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable ignored) {
            }

            System.out.println("=== BcmDiagProbe (Read-Only Gen5W Vehicle Compatibility Inspector) ===");
            ClassLoader cl = getFrameworkClassLoader();
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getSvc = sm.getMethod("getService", String.class);

            // 1. Check live Binder descriptors for BCM & related MICOM services
            System.out.println("--- 1. Live Binder Descriptors ---");
            String bcmDesc = null;
            IBinder bcmBinder = null;
            Map<String, String> svcDescs = new HashMap<>();
            for (String s : TARGET_SVCS) {
                try {
                    IBinder b = (IBinder) getSvc.invoke(null, s);
                    if (b == null) {
                        System.out.println("  " + s + " -> <NOT FOUND>");
                    } else {
                        String d = b.getInterfaceDescriptor();
                        System.out.println("  " + s + " -> " + d);
                        if (d != null && !d.isEmpty()) {
                            svcDescs.put(s, d);
                        }
                        if ("com.hkmc.micom.bcm".equals(s)) {
                            bcmBinder = b;
                            bcmDesc = d;
                        }
                    }
                } catch (Throwable t) {
                    System.out.println("  " + s + " -> ERR(" + t.getClass().getSimpleName() + ")");
                }
            }

            // 2. Dump IBCMService and IBCMListener methods & TRANSACTION_* codes
            System.out.println("--- 2. IBCMService & IBCMListener Full AIDL Table ---");
            if (bcmDesc != null && !bcmDesc.isEmpty()) {
                dumpInterface(cl, "BCM Service", bcmDesc);
            } else {
                dumpInterface(cl, "BCM Service (default)", "com.hkmc.bcm.IBCMService");
            }
            dumpInterface(cl, "BCM Listener", "com.hkmc.bcm.IBCMListener");

            // 3. Call safe 0-arg read-only getters on IBCMService (never mutators!)
            System.out.println("--- 3. IBCMService Read-Only Getters (Live Values) ---");
            if (bcmBinder != null && bcmDesc != null) {
                try {
                    Class<?> stub = Class.forName(bcmDesc + "$Stub", false, cl);
                    Class<?> iface = Class.forName(bcmDesc, false, cl);
                    Object proxy = stub.getMethod("asInterface", IBinder.class).invoke(null, bcmBinder);
                    Method[] methods = iface.getDeclaredMethods();
                    Arrays.sort(methods, new Comparator<Method>() {
                        @Override
                        public int compare(Method a, Method b) {
                            return a.getName().compareTo(b.getName());
                        }
                    });
                    for (Method m : methods) {
                        if (!isSafeGetter(m)) continue;
                        try {
                            Object r = m.invoke(proxy);
                            System.out.println("  OK  " + m.getName() + "() = " + fmtVal(r));
                        } catch (Throwable t) {
                            Throwable c = t.getCause() != null ? t.getCause() : t;
                            System.out.println("  ERR " + m.getName() + "(): "
                                    + c.getClass().getSimpleName() + ": " + c.getMessage());
                        }
                    }
                } catch (Throwable t) {
                    System.out.println("  Getter probe err: " + t);
                }
            }

            // 4. Scan automotive.jar for any other door/lock/bcm/tmu/can classes
            System.out.println("--- 4. Framework Door/Lock/BCM Class Search ---");
            for (String jar : new String[]{"/system/framework/automotive.jar", "/system/framework/automotive-service.jar"}) {
                File f = new File(jar);
                System.out.println("  Scanning " + jar + " (exists=" + f.exists() + ")");
                if (!f.exists()) continue;
                DexFile df = null;
                try {
                    df = new DexFile(jar);
                    List<String> hits = new ArrayList<>();
                    Enumeration<String> en = df.entries();
                    while (en.hasMoreElements()) {
                        String cn = en.nextElement();
                        String l = cn.toLowerCase(Locale.US);
                        if ((l.contains("bcm") || l.contains("door") || l.contains("lock"))
                                && (l.contains("hkmc") || l.contains("mobis"))) {
                            hits.add(cn);
                        }
                    }
                    Collections.sort(hits);
                    for (String cn : hits) {
                        System.out.println("    " + cn);
                    }
                } catch (Throwable t) {
                    System.out.println("    DexFile err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                } finally {
                    if (df != null) {
                        try {
                            df.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }

            // 5. Door / Lock / IGN / Key methods on other MICOM services (TMU, USM, HSCAN, etc.)
            System.out.println("--- 5. Related Door/Lock/IGN Methods on Other MICOM Services ---");
            for (String s : TARGET_SVCS) {
                if ("com.hkmc.micom.bcm".equals(s)) continue;
                String desc = svcDescs.get(s);
                if (desc == null) continue;
                try {
                    Class<?> iface = Class.forName(desc, false, cl);
                    Map<String, Integer> txMap = getTxMap(cl, desc);
                    List<String> hits = new ArrayList<>();
                    for (Method m : iface.getDeclaredMethods()) {
                        if (isVehicleLockOrIgnMethod(m.getName())) {
                            Integer tx = txMap.get(m.getName());
                            hits.add("  [tx=" + (tx != null ? tx : "?") + "] " + fmtMethod(m));
                        }
                    }
                    if (!hits.isEmpty()) {
                        Collections.sort(hits);
                        System.out.println("  Service " + s + " (" + desc + "):");
                        for (String h : hits) System.out.println("  " + h);
                    }
                } catch (Throwable ignored) {
                }
            }

            // 6. Bluetooth stack API compatibility check (privacy-safe: no phone names/MACs)
            System.out.println("--- 6. Bluetooth API Compatibility ---");
            try {
                BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
                System.out.println("  BluetoothAdapter: " + (ba != null ? "present" : "NULL"));
                System.out.println("  has getConnectedHfpAddr(): " + hasMethod(BluetoothAdapter.class, "getConnectedHfpAddr"));
                System.out.println("  has getConnectionState(): " + hasMethod(BluetoothAdapter.class, "getConnectionState"));
                System.out.println("  has BluetoothDevice.getAclState(): " + hasMethod(BluetoothDevice.class, "getAclState"));
                System.out.println("  has BluetoothDevice.isConnected(): " + hasMethod(BluetoothDevice.class, "isConnected"));
                if (ba != null) {
                    System.out.println("  ba.isEnabled(): " + ba.isEnabled() + " state=" + ba.getState());
                    Set<BluetoothDevice> bonded = ba.getBondedDevices();
                    System.out.println("  bondedCount: " + (bonded != null ? bonded.size() : 0));
                }
            } catch (Throwable t) {
                System.out.println("  BT check err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }

            System.out.println("=== BcmDiagProbe Complete ===");
            System.out.flush();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        } finally {
            System.out.flush();
            System.exit(0);
        }
    }
}

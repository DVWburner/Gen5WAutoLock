package com.gen5w.autolock;

import android.content.Context;
import android.os.Build;
import dalvik.system.DexClassLoader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Generates a minimal valid DEX v035 concrete subclass of com.hkmc.bcm.IBCMListener$Stub
 * at runtime so Hyundai/Mobis's own generated IBCMListener$Stub.onTransact() handles every
 * callback's Parcel marshaling (including inout/out byte[] parameters such as
 * onDigitalKeyDataChanged and onModemInfoChanged), avoiding raw Binder Parcel mismatches.
 */
final class BcmStubDexGenerator {
    static final String GENERATED_CLASS_NAME = "com.gen5w.autolock.DynamicBcmListener";
    private static final String GENERATED_TYPE_DESC = "Lcom/gen5w/autolock/DynamicBcmListener;";
    private static final String BRIDGE_TYPE_DESC = "Lcom/gen5w/autolock/AutoLockBridgeService;";

    private static final int ACC_PUBLIC = 0x0001;
    private static final int ACC_CONSTRUCTOR = 0x10000;

    private static final int TYPE_HEADER_ITEM = 0x0000;
    private static final int TYPE_STRING_ID_ITEM = 0x0001;
    private static final int TYPE_TYPE_ID_ITEM = 0x0002;
    private static final int TYPE_PROTO_ID_ITEM = 0x0003;
    private static final int TYPE_METHOD_ID_ITEM = 0x0005;
    private static final int TYPE_CLASS_DEF_ITEM = 0x0006;
    private static final int TYPE_MAP_LIST = 0x1000;
    private static final int TYPE_TYPE_LIST = 0x1001;
    private static final int TYPE_CLASS_DATA_ITEM = 0x2000;
    private static final int TYPE_CODE_ITEM = 0x2001;
    private static final int TYPE_STRING_DATA_ITEM = 0x2002;

    private BcmStubDexGenerator() {
    }

    static Object createListener(Context context, ClassLoader bcmClassLoader,
            Class<?> listenerIface, Class<?> listenerStub) throws Exception {
        byte[] dexBytes = generateDexBytes(listenerIface, listenerStub);

        String fpKey = shortHash((Build.FINGERPRINT != null ? Build.FINGERPRINT : "unknown")
                + "|" + dexBytes.length + "|" + shortHashBytes(dexBytes));
        File filesDir = context.getFilesDir();
        File jarFile = new File(filesDir, "bcm_listener_" + fpKey + ".jar");
        File dexOutDir = context.getDir("bcm_dex", Context.MODE_PRIVATE);

        // Clean stale cached jars from previous firmware/builds
        File[] existing = filesDir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                String n = f.getName();
                if (n.startsWith("bcm_listener_") && n.endsWith(".jar") && !f.equals(jarFile)) {
                    f.delete();
                }
            }
        }
        File[] existingOpt = dexOutDir.listFiles();
        if (existingOpt != null) {
            for (File f : existingOpt) {
                if (!f.getName().contains(fpKey)) {
                    f.delete();
                }
            }
        }

        if (!jarFile.exists() || jarFile.length() == 0) {
            writeDexJar(jarFile, dexBytes);
        }

        DexClassLoader dcl = new DexClassLoader(
                jarFile.getAbsolutePath(),
                dexOutDir.getAbsolutePath(),
                null,
                bcmClassLoader);
        Class<?> genCls = dcl.loadClass(GENERATED_CLASS_NAME);
        Object instance = genCls.getDeclaredConstructor().newInstance();
        if (!listenerStub.isInstance(instance) || !listenerIface.isInstance(instance)) {
            throw new IllegalStateException("Generated listener does not extend " + listenerStub.getName());
        }
        return instance;
    }

    static void writeDexJar(File jarFile, byte[] dexBytes) throws IOException {
        File tmp = new File(jarFile.getAbsolutePath() + ".tmp");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp))) {
            ZipEntry ze = new ZipEntry("classes.dex");
            ze.setTime(0L);
            zos.putNextEntry(ze);
            zos.write(dexBytes);
            zos.closeEntry();
        }
        if (!tmp.renameTo(jarFile)) {
            if (jarFile.exists()) {
                jarFile.delete();
            }
            if (!tmp.renameTo(jarFile)) {
                throw new IOException("Failed to rename " + tmp + " to " + jarFile);
            }
        }
    }

    private static final class MethodSpec {
        final String name;
        final String retDesc;
        final List<String> paramDescs;
        final int paramWords;
        final String shorty;
        final boolean isDoorAll;
        final boolean isIgnChanged;

        MethodSpec(String name, String retDesc, List<String> paramDescs,
                int paramWords, String shorty, boolean isDoorAll, boolean isIgnChanged) {
            this.name = name;
            this.retDesc = retDesc;
            this.paramDescs = paramDescs;
            this.paramWords = paramWords;
            this.shorty = shorty;
            this.isDoorAll = isDoorAll;
            this.isIgnChanged = isIgnChanged;
        }

        String key() {
            StringBuilder sb = new StringBuilder(name).append('(');
            for (String p : paramDescs) sb.append(p);
            sb.append(')').append(retDesc);
            return sb.toString();
        }
    }

    private static final class ProtoKey implements Comparable<ProtoKey> {
        final String shorty;
        final String retDesc;
        final List<String> paramDescs;
        int shortyIdx;
        int retTypeIdx;
        int[] paramTypeIdxs;
        int paramListOff;

        ProtoKey(String shorty, String retDesc, List<String> paramDescs) {
            this.shorty = shorty;
            this.retDesc = retDesc;
            this.paramDescs = paramDescs;
        }

        @Override
        public int compareTo(ProtoKey o) {
            if (this.retTypeIdx != o.retTypeIdx) {
                return Integer.compare(this.retTypeIdx, o.retTypeIdx);
            }
            int min = Math.min(this.paramTypeIdxs.length, o.paramTypeIdxs.length);
            for (int i = 0; i < min; i++) {
                if (this.paramTypeIdxs[i] != o.paramTypeIdxs[i]) {
                    return Integer.compare(this.paramTypeIdxs[i], o.paramTypeIdxs[i]);
                }
            }
            return Integer.compare(this.paramTypeIdxs.length, o.paramTypeIdxs.length);
        }

        String sigKey() {
            StringBuilder sb = new StringBuilder("(");
            for (String p : paramDescs) sb.append(p);
            sb.append(')').append(retDesc);
            return sb.toString();
        }
    }

    private static final class MethodRef implements Comparable<MethodRef> {
        final String classDesc;
        final String name;
        final String protoSigKey;
        int classIdx;
        int nameIdx;
        int protoIdx;

        MethodRef(String classDesc, String name, String protoSigKey) {
            this.classDesc = classDesc;
            this.name = name;
            this.protoSigKey = protoSigKey;
        }

        String fullKey() {
            return classDesc + "->" + name + protoSigKey;
        }

        @Override
        public int compareTo(MethodRef o) {
            if (this.classIdx != o.classIdx) return Integer.compare(this.classIdx, o.classIdx);
            if (this.nameIdx != o.nameIdx) return Integer.compare(this.nameIdx, o.nameIdx);
            return Integer.compare(this.protoIdx, o.protoIdx);
        }
    }

    private static final class CodeItem {
        final int methodIdx;
        final int accessFlags;
        final int registersSize;
        final int insSize;
        final int outsSize;
        final short[] insns;
        int fileOff;

        CodeItem(int methodIdx, int accessFlags, int registersSize, int insSize, int outsSize, short[] insns) {
            this.methodIdx = methodIdx;
            this.accessFlags = accessFlags;
            this.registersSize = registersSize;
            this.insSize = insSize;
            this.outsSize = outsSize;
            this.insns = insns;
        }
    }

    static byte[] generateDexBytes(Class<?> listenerIface, Class<?> listenerStub) throws Exception {
        String superTypeDesc = toDexDesc(listenerStub);

        // Collect all abstract methods to implement in DynamicBcmListener
        Map<String, MethodSpec> methodsByKey = new LinkedHashMap<>();
        List<Method> candidates = new ArrayList<>();
        Collections.addAll(candidates, listenerIface.getMethods());
        Collections.addAll(candidates, listenerIface.getDeclaredMethods());
        Collections.addAll(candidates, listenerStub.getDeclaredMethods());

        for (Method m : candidates) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            if ("asBinder".equals(m.getName()) && m.getParameterTypes().length == 0) continue;
            // Skip methods already concretely implemented by Stub (e.g. onTransact, asInterface)
            try {
                Method stubM = listenerStub.getMethod(m.getName(), m.getParameterTypes());
                if (!Modifier.isAbstract(stubM.getModifiers())) {
                    continue;
                }
            } catch (NoSuchMethodException ignored) {
            }

            Class<?>[] pts = m.getParameterTypes();
            Class<?> rt = m.getReturnType();
            List<String> pDescs = new ArrayList<>(pts.length);
            StringBuilder shorty = new StringBuilder();
            shorty.append(toShorty(rt));
            int words = 0;
            for (Class<?> pt : pts) {
                String d = toDexDesc(pt);
                pDescs.add(d);
                shorty.append(toShorty(pt));
                words += (pt == long.class || pt == double.class) ? 2 : 1;
            }
            String retDesc = toDexDesc(rt);
            boolean isDoorAll = "onDoorAllStateChanged".equals(m.getName())
                    && rt == void.class && pts.length == 10 && allInts(pts);
            boolean isIgnChanged = "onIgnitionChanged".equals(m.getName())
                    && rt == void.class && pts.length == 1 && pts[0] == int.class;

            MethodSpec spec = new MethodSpec(m.getName(), retDesc, pDescs, words,
                    shorty.toString(), isDoorAll, isIgnChanged);
            methodsByKey.put(spec.key(), spec);
        }

        List<MethodSpec> virtualSpecs = new ArrayList<>(methodsByKey.values());
        boolean hasDoorAll = false;
        boolean hasIgnChanged = false;
        for (MethodSpec ms : virtualSpecs) {
            if (ms.isDoorAll) hasDoorAll = true;
            if (ms.isIgnChanged) hasIgnChanged = true;
        }
        if (!hasDoorAll) {
            throw new NoSuchMethodException("onDoorAllStateChanged(10 ints) not found on " + listenerIface.getName());
        }

        // 1. Collect all strings, types, protos, and method_ids
        TreeSet<String> stringSet = new TreeSet<>(UTF8_COMPARATOR);
        TreeSet<String> typeSet = new TreeSet<>(UTF8_COMPARATOR);
        Map<String, ProtoKey> protoMap = new HashMap<>();
        Map<String, MethodRef> methodMap = new HashMap<>();

        typeSet.add(GENERATED_TYPE_DESC);
        typeSet.add(superTypeDesc);
        typeSet.add(BRIDGE_TYPE_DESC);
        typeSet.add("V");
        stringSet.add("<init>");
        stringSet.add("V");

        addProto(protoMap, stringSet, typeSet, "V", "V", Collections.<String>emptyList());
        addMethodRef(methodMap, stringSet, superTypeDesc, "<init>", "()V");
        addMethodRef(methodMap, stringSet, GENERATED_TYPE_DESC, "<init>", "()V");

        List<String> tenIntDescs = new ArrayList<>(10);
        for (int i = 0; i < 10; i++) tenIntDescs.add("I");
        addProto(protoMap, stringSet, typeSet, "VIIIIIIIIII", "V", tenIntDescs);
        addMethodRef(methodMap, stringSet, BRIDGE_TYPE_DESC, "onBcmDoorAllStateChanged", "(IIIIIIIIII)V");

        if (hasIgnChanged) {
            addProto(protoMap, stringSet, typeSet, "VI", "V", Collections.singletonList("I"));
            addMethodRef(methodMap, stringSet, BRIDGE_TYPE_DESC, "onBcmIgnitionChanged", "(I)V");
        }

        for (MethodSpec ms : virtualSpecs) {
            addProto(protoMap, stringSet, typeSet, ms.shorty, ms.retDesc, ms.paramDescs);
            String sigKey = "(" + join(ms.paramDescs) + ")" + ms.retDesc;
            addMethodRef(methodMap, stringSet, GENERATED_TYPE_DESC, ms.name, sigKey);
        }

        // Add all type descriptors into stringSet
        stringSet.addAll(typeSet);

        // Build sorted string index
        List<String> strings = new ArrayList<>(stringSet);
        Map<String, Integer> stringIdx = new HashMap<>(strings.size() * 2);
        for (int i = 0; i < strings.size(); i++) {
            stringIdx.put(strings.get(i), i);
        }

        // Build sorted type index (sorted by string descriptor index)
        List<String> types = new ArrayList<>(typeSet);
        Collections.sort(types, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return Integer.compare(stringIdx.get(a), stringIdx.get(b));
            }
        });
        Map<String, Integer> typeIdx = new HashMap<>(types.size() * 2);
        for (int i = 0; i < types.size(); i++) {
            typeIdx.put(types.get(i), i);
        }

        // Build sorted proto index
        List<ProtoKey> protos = new ArrayList<>(protoMap.values());
        for (ProtoKey pk : protos) {
            pk.shortyIdx = stringIdx.get(pk.shorty);
            pk.retTypeIdx = typeIdx.get(pk.retDesc);
            pk.paramTypeIdxs = new int[pk.paramDescs.size()];
            for (int i = 0; i < pk.paramDescs.size(); i++) {
                pk.paramTypeIdxs[i] = typeIdx.get(pk.paramDescs.get(i));
            }
        }
        Collections.sort(protos);
        Map<String, Integer> protoIdx = new HashMap<>(protos.size() * 2);
        for (int i = 0; i < protos.size(); i++) {
            protoIdx.put(protos.get(i).sigKey(), i);
        }

        // Build sorted method_id index
        List<MethodRef> methodRefs = new ArrayList<>(methodMap.values());
        for (MethodRef mr : methodRefs) {
            mr.classIdx = typeIdx.get(mr.classDesc);
            mr.nameIdx = stringIdx.get(mr.name);
            mr.protoIdx = protoIdx.get(mr.protoSigKey);
        }
        Collections.sort(methodRefs);
        Map<String, Integer> methodIdx = new HashMap<>(methodRefs.size() * 2);
        for (int i = 0; i < methodRefs.size(); i++) {
            methodIdx.put(methodRefs.get(i).fullKey(), i);
        }

        // 2. Build CodeItems for <init> and each virtual method
        int superInitIdx = methodIdx.get(superTypeDesc + "-><init>()V");
        int selfInitIdx = methodIdx.get(GENERATED_TYPE_DESC + "-><init>()V");
        int doorTargetIdx = methodIdx.get(BRIDGE_TYPE_DESC + "->onBcmDoorAllStateChanged(IIIIIIIIII)V");
        Integer ignTargetIdx = hasIgnChanged
                ? methodIdx.get(BRIDGE_TYPE_DESC + "->onBcmIgnitionChanged(I)V") : null;

        List<CodeItem> directCodes = new ArrayList<>();
        // invoke-direct {v0}, super.<init>()V ; return-void
        directCodes.add(new CodeItem(
                selfInitIdx, ACC_PUBLIC | ACC_CONSTRUCTOR,
                1, 1, 1,
                new short[]{ (short) 0x1070, (short) superInitIdx, 0x0000, 0x000e }));

        List<CodeItem> virtualCodes = new ArrayList<>();
        for (MethodSpec ms : virtualSpecs) {
            String sigKey = "(" + join(ms.paramDescs) + ")" + ms.retDesc;
            int mIdx = methodIdx.get(GENERATED_TYPE_DESC + "->" + ms.name + sigKey);
            int insSize = 1 + ms.paramWords;

            if (ms.isDoorAll) {
                // invoke-static/range {v1 .. v10}, AutoLockBridgeService.onBcmDoorAllStateChanged ; return-void
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize, insSize, 10,
                        new short[]{ (short) 0x0a77, (short) doorTargetIdx, 0x0001, 0x000e }));
            } else if (ms.isIgnChanged && ignTargetIdx != null) {
                // invoke-static {v1}, AutoLockBridgeService.onBcmIgnitionChanged ; return-void
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize, insSize, 1,
                        new short[]{ (short) 0x1071, (short) ignTargetIdx.intValue(), 0x0001, 0x000e }));
            } else if ("V".equals(ms.retDesc)) {
                // return-void
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize, insSize, 0,
                        new short[]{ 0x000e }));
            } else if ("J".equals(ms.retDesc) || "D".equals(ms.retDesc)) {
                // const-wide/16 v0, 0 ; return-wide v0
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize + 2, insSize, 0,
                        new short[]{ 0x0016, 0x0000, 0x0010 }));
            } else if (ms.retDesc.startsWith("L") || ms.retDesc.startsWith("[")) {
                // const/4 v0, 0 ; return-object v0
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize + 1, insSize, 0,
                        new short[]{ 0x0012, 0x0011 }));
            } else {
                // 32-bit primitive (Z, B, C, S, I, F): const/4 v0, 0 ; return v0
                virtualCodes.add(new CodeItem(
                        mIdx, ACC_PUBLIC,
                        insSize + 1, insSize, 0,
                        new short[]{ 0x0012, 0x000f }));
            }
        }
        Collections.sort(virtualCodes, new Comparator<CodeItem>() {
            @Override
            public int compare(CodeItem a, CodeItem b) {
                return Integer.compare(a.methodIdx, b.methodIdx);
            }
        });

        // 3. Layout DEX sections
        int headerSize = 0x70;
        int stringIdsOff = headerSize;
        int typeIdsOff = stringIdsOff + strings.size() * 4;
        int protoIdsOff = typeIdsOff + types.size() * 4;
        int methodIdsOff = protoIdsOff + protos.size() * 12;
        int classDefsOff = methodIdsOff + methodRefs.size() * 8;
        int dataOff = classDefsOff + 32; // 1 class_def_item = 32 bytes

        ByteArrayOutputStream dataSec = new ByteArrayOutputStream();

        // 3a. Type lists (4-byte aligned, deduplicated by exact param type_idx list)
        List<ProtoKey> uniqueTypeLists = new ArrayList<>();
        Map<String, Integer> typeListOffByKey = new HashMap<>();
        int typeListSectionOff = 0;
        for (ProtoKey pk : protos) {
            if (pk.paramTypeIdxs.length == 0) {
                pk.paramListOff = 0;
                continue;
            }
            String tlKey = joinCsv(pk.paramDescs);
            Integer existingOff = typeListOffByKey.get(tlKey);
            if (existingOff != null) {
                pk.paramListOff = existingOff;
                continue;
            }
            align4(dataSec);
            int off = dataOff + dataSec.size();
            if (typeListSectionOff == 0) typeListSectionOff = off;
            pk.paramListOff = off;
            typeListOffByKey.put(tlKey, off);
            uniqueTypeLists.add(pk);
            writeInt(dataSec, pk.paramTypeIdxs.length);
            for (int ti : pk.paramTypeIdxs) {
                writeShort(dataSec, ti);
            }
        }

        // 3b. Code items (4-byte aligned)
        align4(dataSec);
        int codeSectionOff = dataOff + dataSec.size();
        List<CodeItem> allCodes = new ArrayList<>(directCodes.size() + virtualCodes.size());
        allCodes.addAll(directCodes);
        allCodes.addAll(virtualCodes);
        for (CodeItem ci : allCodes) {
            align4(dataSec);
            ci.fileOff = dataOff + dataSec.size();
            writeShort(dataSec, ci.registersSize);
            writeShort(dataSec, ci.insSize);
            writeShort(dataSec, ci.outsSize);
            writeShort(dataSec, 0); // tries_size
            writeInt(dataSec, 0);   // debug_info_off
            writeInt(dataSec, ci.insns.length);
            for (short insn : ci.insns) {
                writeShort(dataSec, insn & 0xFFFF);
            }
        }

        // 3c. String data items
        int stringDataSectionOff = dataOff + dataSec.size();
        int[] stringDataOffs = new int[strings.size()];
        for (int i = 0; i < strings.size(); i++) {
            stringDataOffs[i] = dataOff + dataSec.size();
            byte[] utf8 = strings.get(i).getBytes(StandardCharsets.UTF_8);
            writeUleb128(dataSec, strings.get(i).length());
            dataSec.write(utf8);
            dataSec.write(0);
        }

        // 3d. Class data item
        int classDataOff = dataOff + dataSec.size();
        writeUleb128(dataSec, 0); // static_fields_size
        writeUleb128(dataSec, 0); // instance_fields_size
        writeUleb128(dataSec, directCodes.size());
        writeUleb128(dataSec, virtualCodes.size());
        int prevIdx = 0;
        for (CodeItem ci : directCodes) {
            writeUleb128(dataSec, ci.methodIdx - prevIdx);
            writeUleb128(dataSec, ci.accessFlags);
            writeUleb128(dataSec, ci.fileOff);
            prevIdx = ci.methodIdx;
        }
        prevIdx = 0;
        for (CodeItem ci : virtualCodes) {
            writeUleb128(dataSec, ci.methodIdx - prevIdx);
            writeUleb128(dataSec, ci.accessFlags);
            writeUleb128(dataSec, ci.fileOff);
            prevIdx = ci.methodIdx;
        }

        // 3e. Map list (4-byte aligned)
        align4(dataSec);
        int mapOff = dataOff + dataSec.size();
        List<int[]> mapEntries = new ArrayList<>();
        mapEntries.add(new int[]{ TYPE_HEADER_ITEM, 1, 0 });
        mapEntries.add(new int[]{ TYPE_STRING_ID_ITEM, strings.size(), stringIdsOff });
        mapEntries.add(new int[]{ TYPE_TYPE_ID_ITEM, types.size(), typeIdsOff });
        mapEntries.add(new int[]{ TYPE_PROTO_ID_ITEM, protos.size(), protoIdsOff });
        mapEntries.add(new int[]{ TYPE_METHOD_ID_ITEM, methodRefs.size(), methodIdsOff });
        mapEntries.add(new int[]{ TYPE_CLASS_DEF_ITEM, 1, classDefsOff });
        if (!uniqueTypeLists.isEmpty()) {
            mapEntries.add(new int[]{ TYPE_TYPE_LIST, uniqueTypeLists.size(), typeListSectionOff });
        }
        mapEntries.add(new int[]{ TYPE_CODE_ITEM, allCodes.size(), codeSectionOff });
        mapEntries.add(new int[]{ TYPE_STRING_DATA_ITEM, strings.size(), stringDataSectionOff });
        mapEntries.add(new int[]{ TYPE_CLASS_DATA_ITEM, 1, classDataOff });
        mapEntries.add(new int[]{ TYPE_MAP_LIST, 1, mapOff });

        writeInt(dataSec, mapEntries.size());
        for (int[] me : mapEntries) {
            writeShort(dataSec, me[0]);
            writeShort(dataSec, 0);
            writeInt(dataSec, me[1]);
            writeInt(dataSec, me[2]);
        }

        byte[] dataBytes = dataSec.toByteArray();
        int fileSize = dataOff + dataBytes.length;

        // 4. Assemble full DEX file
        ByteArrayOutputStream out = new ByteArrayOutputStream(fileSize);
        // Header (112 bytes)
        out.write(new byte[]{ 'd', 'e', 'x', '\n', '0', '3', '5', 0 }); // magic (8)
        writeInt(out, 0);                   // checksum placeholder (4)
        out.write(new byte[20]);            // signature placeholder (20)
        writeInt(out, fileSize);            // file_size
        writeInt(out, headerSize);          // header_size (0x70)
        writeInt(out, 0x12345678);          // endian_tag
        writeInt(out, 0);                   // link_size
        writeInt(out, 0);                   // link_off
        writeInt(out, mapOff);              // map_off
        writeInt(out, strings.size());      // string_ids_size
        writeInt(out, stringIdsOff);        // string_ids_off
        writeInt(out, types.size());        // type_ids_size
        writeInt(out, typeIdsOff);          // type_ids_off
        writeInt(out, protos.size());       // proto_ids_size
        writeInt(out, protoIdsOff);         // proto_ids_off
        writeInt(out, 0);                   // field_ids_size
        writeInt(out, 0);                   // field_ids_off
        writeInt(out, methodRefs.size());   // method_ids_size
        writeInt(out, methodIdsOff);        // method_ids_off
        writeInt(out, 1);                   // class_defs_size
        writeInt(out, classDefsOff);        // class_defs_off
        writeInt(out, dataBytes.length);    // data_size
        writeInt(out, dataOff);             // data_off

        // string_ids
        for (int off : stringDataOffs) {
            writeInt(out, off);
        }
        // type_ids
        for (String t : types) {
            writeInt(out, stringIdx.get(t));
        }
        // proto_ids
        for (ProtoKey pk : protos) {
            writeInt(out, pk.shortyIdx);
            writeInt(out, pk.retTypeIdx);
            writeInt(out, pk.paramListOff);
        }
        // method_ids
        for (MethodRef mr : methodRefs) {
            writeShort(out, mr.classIdx);
            writeShort(out, mr.protoIdx);
            writeInt(out, mr.nameIdx);
        }
        // class_defs (1 entry, 32 bytes)
        writeInt(out, typeIdx.get(GENERATED_TYPE_DESC)); // class_idx
        writeInt(out, ACC_PUBLIC);                       // access_flags
        writeInt(out, typeIdx.get(superTypeDesc));       // superclass_idx
        writeInt(out, 0);                                // interfaces_off
        writeInt(out, 0xFFFFFFFF);                       // source_file_idx (NO_INDEX)
        writeInt(out, 0);                                // annotations_off
        writeInt(out, classDataOff);                     // class_data_off
        writeInt(out, 0);                                // static_values_off

        // data section
        out.write(dataBytes);

        byte[] dex = out.toByteArray();

        // 5. Patch SHA-1 signature [12..32) and Adler32 checksum [8..12)
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(dex, 32, dex.length - 32);
        byte[] sig = sha1.digest();
        System.arraycopy(sig, 0, dex, 12, 20);

        Adler32 adler = new Adler32();
        adler.update(dex, 12, dex.length - 12);
        long csum = adler.getValue();
        dex[8] = (byte) (csum & 0xFF);
        dex[9] = (byte) ((csum >>> 8) & 0xFF);
        dex[10] = (byte) ((csum >>> 16) & 0xFF);
        dex[11] = (byte) ((csum >>> 24) & 0xFF);

        return dex;
    }

    private static void addProto(Map<String, ProtoKey> protoMap, TreeSet<String> strings,
            TreeSet<String> types, String shorty, String retDesc, List<String> paramDescs) {
        String sigKey = "(" + join(paramDescs) + ")" + retDesc;
        if (!protoMap.containsKey(sigKey)) {
            protoMap.put(sigKey, new ProtoKey(shorty, retDesc, paramDescs));
            strings.add(shorty);
            types.add(retDesc);
            types.addAll(paramDescs);
        }
    }

    private static void addMethodRef(Map<String, MethodRef> methodMap, TreeSet<String> strings,
            String classDesc, String name, String protoSigKey) {
        String key = classDesc + "->" + name + protoSigKey;
        if (!methodMap.containsKey(key)) {
            methodMap.put(key, new MethodRef(classDesc, name, protoSigKey));
            strings.add(name);
        }
    }

    private static boolean allInts(Class<?>[] pts) {
        for (Class<?> c : pts) {
            if (c != int.class) return false;
        }
        return true;
    }

    private static String toDexDesc(Class<?> c) {
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == byte.class) return "B";
        if (c == char.class) return "C";
        if (c == short.class) return "S";
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c.isArray()) return "[" + toDexDesc(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }

    private static char toShorty(Class<?> c) {
        if (c == void.class) return 'V';
        if (c == boolean.class) return 'Z';
        if (c == byte.class) return 'B';
        if (c == char.class) return 'C';
        if (c == short.class) return 'S';
        if (c == int.class) return 'I';
        if (c == long.class) return 'J';
        if (c == float.class) return 'F';
        if (c == double.class) return 'D';
        return 'L';
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) sb.append(s);
        return sb.toString();
    }

    private static String joinCsv(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static void align4(ByteArrayOutputStream out) {
        while ((out.size() & 3) != 0) {
            out.write(0);
        }
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeUleb128(ByteArrayOutputStream out, int value) {
        int v = value;
        do {
            int b = v & 0x7F;
            v >>>= 7;
            if (v != 0) b |= 0x80;
            out.write(b);
        } while (v != 0);
    }

    private static String shortHash(String s) {
        return shortHashBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String shortHashBytes(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                int v = d[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "000000000000";
        }
    }

    private static final Comparator<String> UTF8_COMPARATOR = new Comparator<String>() {
        @Override
        public int compare(String a, String b) {
            byte[] ba = a.getBytes(StandardCharsets.UTF_8);
            byte[] bb = b.getBytes(StandardCharsets.UTF_8);
            int min = Math.min(ba.length, bb.length);
            for (int i = 0; i < min; i++) {
                int da = ba[i] & 0xFF;
                int db = bb[i] & 0xFF;
                if (da != db) return Integer.compare(da, db);
            }
            return Integer.compare(ba.length, bb.length);
        }
    };
}

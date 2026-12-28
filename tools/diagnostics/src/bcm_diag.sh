#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
export LD_LIBRARY_PATH=/vendor/lib:/system/lib

find_usb() {
    self_dir=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
    case "$self_dir" in
        /storage/usb*|/mnt/media_rw/usb*|/udisk*|/mnt/usb*)
            if [ -d "$self_dir" ] && [ -w "$self_dir" ]; then
                echo "$self_dir"
                return 0
            fi
            ;;
    esac
    for cand in /storage/usb0 /storage/usb1 /storage/usb2 /storage/usb3 /mnt/media_rw/usb0 /mnt/media_rw/usb1 /mnt/media_rw/usb2 /mnt/media_rw/usb3 /mnt/usb0 /udisk; do
        if [ -d "$cand" ] && [ -w "$cand" ]; then
            if [ -f "$cand/bcm_diag.sh" ] || grep " $cand " /proc/mounts >/dev/null 2>&1; then
                echo "$cand"
                return 0
            fi
        fi
    done
    return 1
}

USB=$(find_usb)
FALLBACK="/data/nemesis/bcm_diag_report.txt"
mkdir -p /data/nemesis 2>/dev/null

RUN_NUM=1
if [ -n "$USB" ]; then
    while [ -f "$USB/bcm_diag_report_${RUN_NUM}.txt" ]; do
        RUN_NUM=$((RUN_NUM + 1))
    done
    OUT="$USB/bcm_diag_report_${RUN_NUM}.txt"
    echo "Run #${RUN_NUM} started at $(date)" > "$USB/BCM_DIAG_RUNNING.txt"
    rm -f "$USB/BCM_DIAG_DONE.txt" 2>/dev/null
    sync
else
    OUT="$FALLBACK"
fi

if echo "test_bcm" | grep -i -E "bcm|lock" >/dev/null 2>&1; then
    HAS_E=1
else
    HAS_E=0
fi

run_timed() {
    tsec="$1"
    shift
    "$@" &
    cpid=$!
    (
        exec >/dev/null 2>&1
        sleep "$tsec"
        kill -9 "$cpid" 2>/dev/null
    ) &
    wpid=$!
    wait "$cpid" 2>/dev/null
    kill -9 "$wpid" 2>/dev/null
}

# Pure-shell line limiters (KitKat Gen5W firmwares often lack head/tail)
write_first_lines() {
    max_l="$1"
    cnt=0
    while IFS= read -r l; do
        cnt=$((cnt + 1))
        if [ "$cnt" -le "$max_l" ]; then
            echo "$l" >> "$OUT"
        fi
    done
    if [ "$cnt" -gt "$max_l" ]; then
        echo "... (truncated at $max_l of $cnt lines)" >> "$OUT"
    fi
}

write_last_lines_file() {
    max_l="$1"
    src="$2"
    [ -f "$src" ] || return 0
    total=0
    while IFS= read -r _l; do
        total=$((total + 1))
    done < "$src"
    skip=0
    if [ "$total" -gt "$max_l" ]; then
        skip=$((total - max_l))
    fi
    idx=0
    while IFS= read -r l; do
        idx=$((idx + 1))
        if [ "$idx" -gt "$skip" ]; then
            echo "$l" >> "$OUT"
        fi
    done < "$src"
}

section() {
    echo "" >> "$OUT"
    echo "================================================================" >> "$OUT"
    echo "=== $1" >> "$OUT"
    echo "================================================================" >> "$OUT"
}

echo "Gen5W Timed Auto-Lock & BCM Diagnostic Report (Run #${RUN_NUM})" > "$OUT"
echo "Generated: $(date)" >> "$OUT"
echo "UID: $(id)" >> "$OUT"
echo "USB Path: $USB" >> "$OUT"
echo "ro.build.display.id: $(getprop ro.build.display.id 2>/dev/null)" >> "$OUT"
echo "ro.build.fingerprint: $(getprop ro.build.fingerprint 2>/dev/null)" >> "$OUT"
echo "ro.build.version.release: $(getprop ro.build.version.release 2>/dev/null)" >> "$OUT"
echo "ro.build.version.sdk: $(getprop ro.build.version.sdk 2>/dev/null)" >> "$OUT"
echo "ro.product.model: $(getprop ro.product.model 2>/dev/null)" >> "$OUT"
echo "ro.product.device: $(getprop ro.product.device 2>/dev/null)" >> "$OUT"
echo "ro.mobis.onebindir: $(getprop ro.mobis.onebindir 2>/dev/null)" >> "$OUT"

section "1. TIMED AUTO-LOCK PACKAGE & STATE (/data/nemesis/autolock)"
echo "--- dumpsys package com.gen5w.autolock ---" >> "$OUT"
if [ "$HAS_E" = "1" ]; then
    run_timed 4 dumpsys package com.gen5w.autolock 2>&1 | grep -i -E "versionCode|versionName|firstInstallTime|lastUpdateTime|codePath|grantedPermissions|BLUETOOTH|GET_TASKS|userId" >> "$OUT" 2>&1
else
    run_timed 4 dumpsys package com.gen5w.autolock 2>&1 | write_first_lines 80
fi
echo "--- ls -la /data/nemesis/autolock ---" >> "$OUT"
ls -la /data/nemesis/autolock >> "$OUT" 2>&1
echo "--- state & config files ---" >> "$OUT"
for f in enabled delay ignore_hatch use_wifi use_bt use_timer require_phone bcm_tx ign_state door_state lock_state bt_connected wifi_state status; do
    if [ -f "/data/nemesis/autolock/$f" ]; then
        echo ">>> $f <<<" >> "$OUT"
        cat "/data/nemesis/autolock/$f" >> "$OUT" 2>&1
        echo "" >> "$OUT"
    else
        echo ">>> $f = <missing> <<<" >> "$OUT"
    fi
done
echo "--- last 200 lines of /data/nemesis/autolock/autolock.log ---" >> "$OUT"
if [ -f /data/nemesis/autolock/autolock.log ]; then
    write_last_lines_file 200 /data/nemesis/autolock/autolock.log
else
    echo "<no autolock.log>" >> "$OUT"
fi

section "2. RUNNING PROCESSES (AUTOLOCK / BCM / NEMESIS)"
if [ "$HAS_E" = "1" ]; then
    ps 2>&1 | grep -i -E "autolock|nemesis|bcm|micom|hkmc|blue" >> "$OUT" 2>&1
else
    ps 2>&1 | grep -i "autolock" >> "$OUT" 2>&1
fi

section "3. JAVA BCM AIDL REFLECTION & READ-ONLY PROBE (BcmDiagProbe)"
PROBE_SRC=""
if [ -n "$USB" ] && [ -f "$USB/bcm_diag_probe.jar" ]; then
    PROBE_SRC="$USB/bcm_diag_probe.jar"
elif [ -f "$(dirname "$0")/bcm_diag_probe.jar" ]; then
    PROBE_SRC="$(dirname "$0")/bcm_diag_probe.jar"
fi

if [ -n "$PROBE_SRC" ]; then
    TMP_DIR="/data/nemesis/bcm_diag_tmp"
    rm -rf "$TMP_DIR" 2>/dev/null
    mkdir -p "$TMP_DIR/dalvik-cache" 2>/dev/null
    chmod 777 "$TMP_DIR" "$TMP_DIR/dalvik-cache" 2>/dev/null
    cp "$PROBE_SRC" "$TMP_DIR/bcm_diag_probe.jar" 2>/dev/null
    chmod 644 "$TMP_DIR/bcm_diag_probe.jar" 2>/dev/null

    PROBE_OUT="$TMP_DIR/probe_out.txt"
    echo "--- Running via app_process ---" >> "$OUT"
    (
        export ANDROID_DATA="$TMP_DIR"
        export CLASSPATH="$TMP_DIR/bcm_diag_probe.jar"
        run_timed 10 app_process /system/bin BcmDiagProbe
    ) > "$PROBE_OUT" 2>&1
    cat "$PROBE_OUT" >> "$OUT" 2>&1

    if ! grep "BcmDiagProbe Complete" "$PROBE_OUT" >/dev/null 2>&1; then
        echo "--- Fallback: Running via dalvikvm ---" >> "$OUT"
        (
            export ANDROID_DATA="$TMP_DIR"
            run_timed 10 dalvikvm -cp "$TMP_DIR/bcm_diag_probe.jar" BcmDiagProbe
        ) >> "$OUT" 2>&1
    fi
    rm -rf "$TMP_DIR" 2>/dev/null
else
    echo "<bcm_diag_probe.jar not found next to bcm_diag.sh>" >> "$OUT"
fi

section "4. BINDER SERVICE LIST & BCM/MICOM DUMPSYS"
echo "--- service list ---" >> "$OUT"
run_timed 4 service list >> "$OUT" 2>&1

for svc in \
    com.hkmc.micom.bcm \
    com.hkmc.micom.usm \
    com.hkmc.micom.hscanmicomservice \
    com.hkmc.micom.micomdata \
    com.hkmc.micom.tmu \
    com.hkmc.micom.vehicleoption \
    com.hkmc.micom.system \
    com.hkmc.micom.power
do
    echo ">>> dumpsys $svc <<<" >> "$OUT"
    run_timed 3 dumpsys "$svc" 2>&1 | write_first_lines 250
done

section "5. FRAMEWORK LISTING & RELEVANT LOGCAT"
echo "--- /system/framework ---" >> "$OUT"
ls -la /system/framework >> "$OUT" 2>&1

echo "--- logcat (AutoLock / BCMService / IBCM / DynamicBcmListener) ---" >> "$OUT"
LOG_TMP="/data/nemesis/bcm_diag_logcat.tmp"
if [ "$HAS_E" = "1" ]; then
    run_timed 5 logcat -d -v time 2>&1 | grep -i -E "autolock|BCMService|IBCM|BcmStub|DynamicBcm|lockDoor|onDoorAllState|onIgnition|com\.gen5w" > "$LOG_TMP" 2>&1
else
    run_timed 5 logcat -d -v time 2>&1 | grep -i "BCM" > "$LOG_TMP" 2>&1
fi
write_last_lines_file 250 "$LOG_TMP"
rm -f "$LOG_TMP" 2>/dev/null

section "6. NETWORK / WI-FI INTERFACES (FOR WI-FI TRIGGER COMPATIBILITY)"
echo "--- /proc/net/arp ---" >> "$OUT"
cat /proc/net/arp >> "$OUT" 2>&1
echo "--- ip addr / ifconfig ---" >> "$OUT"
ip addr >> "$OUT" 2>&1 || ifconfig >> "$OUT" 2>&1

echo "" >> "$OUT"
echo "=== END OF REPORT (Run #${RUN_NUM}, $(date)) ===" >> "$OUT"

if [ "$OUT" != "$FALLBACK" ]; then
    cp "$OUT" "$FALLBACK" 2>/dev/null
    rm -f "$USB/BCM_DIAG_RUNNING.txt" 2>/dev/null
    echo "Run #${RUN_NUM} completed at $(date) -> bcm_diag_report_${RUN_NUM}.txt" > "$USB/BCM_DIAG_DONE.txt"
fi
chmod 666 "$OUT" "$FALLBACK" 2>/dev/null
sync
sync
exit 0

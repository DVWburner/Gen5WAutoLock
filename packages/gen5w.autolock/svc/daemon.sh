#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
export LD_LIBRARY_PATH=/vendor/lib:/system/lib

# Build variant flag: 0 = Standard/Store (phone required), 1 = GitHub Timer Edition
ALLOW_TIMER_FALLBACK=0

BASE="/data/nemesis/autolock"
mkdir -p "$BASE"
chmod 777 "$BASE"

CFG_ENABLED="$BASE/enabled"
CFG_DELAY="$BASE/delay"
CFG_IGNORE_HATCH="$BASE/ignore_hatch"
CFG_USE_WIFI="$BASE/use_wifi"
CFG_USE_BT="$BASE/use_bt"
CFG_USE_TIMER="$BASE/use_timer"
LEGACY_REQUIRE_PHONE="$BASE/require_phone"
DOOR_FILE="$BASE/door_state"
LOCK_STATE_FILE="$BASE/lock_state"
IGN_STATE_FILE="$BASE/ign_state"
BCM_TX_FILE="$BASE/bcm_tx"
BT_CONN_FILE="$BASE/bt_connected"
WIFI_STATE_FILE="$BASE/wifi_state"
STATUS_FILE="$BASE/status"
LOCAL_LOG="$BASE/autolock.log"

CUR_BOOT_ID=""
[ -f /proc/sys/kernel/random/boot_id ] && read -r CUR_BOOT_ID < /proc/sys/kernel/random/boot_id 2>/dev/null
CUR_FP=$(getprop ro.build.fingerprint 2>/dev/null)

[ -f "$CFG_ENABLED" ] || echo "0" > "$CFG_ENABLED"
[ -f "$CFG_DELAY" ] || echo "10" > "$CFG_DELAY"
[ -f "$CFG_IGNORE_HATCH" ] || echo "1" > "$CFG_IGNORE_HATCH"
[ -f "$CFG_USE_WIFI" ] || echo "1" > "$CFG_USE_WIFI"
[ -f "$CFG_USE_BT" ] || echo "1" > "$CFG_USE_BT"
if [ "$ALLOW_TIMER_FALLBACK" = "1" ]; then
    if [ ! -f "$CFG_USE_TIMER" ]; then
        if [ -f "$LEGACY_REQUIRE_PHONE" ]; then
            legacy_req=""
            read -r legacy_req < "$LEGACY_REQUIRE_PHONE" 2>/dev/null
            if [ "$legacy_req" = "0" ]; then
                echo "1" > "$CFG_USE_TIMER"
            else
                echo "0" > "$CFG_USE_TIMER"
            fi
        else
            echo "0" > "$CFG_USE_TIMER"
        fi
    fi
else
    # Standard edition: Timer Fallback is deprecated; unconditionally enforce use_timer=0
    echo "0" > "$CFG_USE_TIMER"
fi
[ -f "$DOOR_FILE" ] || echo "0 1 0" > "$DOOR_FILE"
[ -f "$LOCK_STATE_FILE" ] || echo "0 1 1 1 1" > "$LOCK_STATE_FILE"
[ -f "$BT_CONN_FILE" ] || echo "0" > "$BT_CONN_FILE"
[ -f "$WIFI_STATE_FILE" ] || echo "0 0 none" > "$WIFI_STATE_FILE"
chmod 666 "$CFG_ENABLED" "$CFG_DELAY" "$CFG_IGNORE_HATCH" "$CFG_USE_WIFI" "$CFG_USE_BT" "$CFG_USE_TIMER" "$DOOR_FILE" "$LOCK_STATE_FILE" "$BT_CONN_FILE" "$WIFI_STATE_FILE" 2>/dev/null

find_usb() {
    for cand in /storage/usb0 /storage/usb1 /storage/usb2 /mnt/media_rw/usb0 /mnt/media_rw/usb1 /mnt/media_rw/usb2; do
        if [ -d "$cand" ] && [ -w "$cand" ]; then
            if grep -q " $cand " /proc/mounts 2>/dev/null; then
                echo "$cand"
                return 0
            fi
        fi
    done
    return 1
}

log_msg() {
    ts=$(date "+%Y-%m-%d %H:%M:%S" 2>/dev/null)
    line="[$ts] $1"
    echo "$line" >> "$LOCAL_LOG"
    chmod 666 "$LOCAL_LOG" 2>/dev/null
    usb=$(find_usb)
    if [ -n "$usb" ] && [ -f "$usb/autolock.log" ]; then
        echo "$line" >> "$usb/autolock.log" 2>/dev/null
    fi
}

one_line() {
    out=""
    while IFS= read -r l; do
        if [ -n "$l" ]; then
            if [ -z "$out" ]; then
                out="$l"
            else
                out="$out | $l"
            fi
        fi
    done
    echo "$out"
}

get_wifi_arp_ips() {
    if [ ! -f /proc/net/arp ]; then
        return 1
    fi
    p2p_ips=""
    wlan_ips=""
    while read -r ip hwtype flags mac mask dev; do
        case "$ip" in
            IP*|[a-zA-Z]*) continue ;;
        esac
        if [ "$flags" != "0x0" ] && [ -n "$mac" ] && [ "$mac" != "00:00:00:00:00:00" ]; then
            case "$dev" in
                p2p*)
                    p2p_ips="$p2p_ips $ip"
                    ;;
                wlan*)
                    wlan_ips="$wlan_ips $ip"
                    ;;
            esac
        fi
    done < /proc/net/arp
    all_ips="$p2p_ips $wlan_ips"
    for x in $all_ips; do
        echo "$all_ips"
        return 0
    done
    return 1
}

extract_ping_ms() {
    for tok in $1; do
        case "$tok" in
            time=*)
                val="${tok#time=}"
                val="${val%%.*}"
                case "$val" in
                    [0-9]*)
                        echo "$val"
                        return 0
                        ;;
                esac
                ;;
        esac
    done
    return 1
}

check_wifi_peer() {
    pref_ip="$1"
    cand_ips=$(get_wifi_arp_ips)
    if [ -z "$cand_ips" ]; then
        echo "0 0 none"
        return 0
    fi
    ordered=""
    if [ -n "$pref_ip" ] && [ "$pref_ip" != "none" ]; then
        for ip in $cand_ips; do
            if [ "$ip" = "$pref_ip" ]; then
                ordered="$pref_ip"
                break
            fi
        done
    fi
    for ip in $cand_ips; do
        if [ "$ip" != "$pref_ip" ]; then
            ordered="$ordered $ip"
        fi
    done
    tried=0
    first_ip="none"
    for peer_ip in $ordered; do
        [ "$first_ip" = "none" ] && first_ip="$peer_ip"
        tried=$((tried + 1))
        [ "$tried" -gt 3 ] && break
        pout=$(ping -c 1 -W 1 "$peer_ip" 2>&1)
        if [ $? -eq 0 ]; then
            ms=$(extract_ping_ms "$pout")
            [ -z "$ms" ] && ms=1
            echo "1 $ms $peer_ip"
            return 0
        fi
    done
    echo "0 0 $first_ip"
    return 0
}

compute_door_flags() {
    # Reads "$1"=any_cabin, "$2"=all_cabin_closed, "$3"=trunk_open, "$4"=ignore_hatch
    any_c="$1"
    all_c="$2"
    trunk_o="$3"
    ign_h="$4"
    [ -z "$any_c" ] && any_c=0
    [ -z "$all_c" ] && all_c=1
    [ -z "$trunk_o" ] && trunk_o=0
    [ -z "$ign_h" ] && ign_h=1

    if [ "$ign_h" = "1" ]; then
        eff_any="$any_c"
        eff_closed="$all_c"
    else
        if [ "$any_c" = "1" ] || [ "$trunk_o" = "1" ]; then
            eff_any=1
        else
            eff_any=0
        fi
        if [ "$all_c" = "1" ] && [ "$trunk_o" = "0" ]; then
            eff_closed=1
        else
            eff_closed=0
        fi
    fi
}

trim_log() {
    [ -f "$LOCAL_LOG" ] || return 0
    if tail -n 200 "$LOCAL_LOG" > "$LOCAL_LOG.tmp" 2>/dev/null && [ -s "$LOCAL_LOG.tmp" ]; then
        mv "$LOCAL_LOG.tmp" "$LOCAL_LOG" 2>/dev/null
        chmod 666 "$LOCAL_LOG" 2>/dev/null
        return 0
    fi
    rm -f "$LOCAL_LOG.tmp" 2>/dev/null
    total=0
    while IFS= read -r _line; do
        total=$((total + 1))
    done < "$LOCAL_LOG"
    if [ "$total" -gt 200 ]; then
        skip=$((total - 200))
        idx=0
        : > "$LOCAL_LOG.tmp"
        while IFS= read -r _line; do
            idx=$((idx + 1))
            if [ "$idx" -gt "$skip" ]; then
                echo "$_line" >> "$LOCAL_LOG.tmp"
            fi
        done < "$LOCAL_LOG"
        if [ -s "$LOCAL_LOG.tmp" ]; then
            mv "$LOCAL_LOG.tmp" "$LOCAL_LOG" 2>/dev/null
            chmod 666 "$LOCAL_LOG" 2>/dev/null
        else
            rm -f "$LOCAL_LOG.tmp" 2>/dev/null
        fi
    fi
}

is_pos_int() {
    case "$1" in
        ''|*[!0-9]*) return 1 ;;
        0) return 1 ;;
        *) return 0 ;;
    esac
}

load_verified_bcm() {
    bcm_ready=0
    bcm_ok=""
    bcm_boot=""
    bcm_fp=""
    bcm_iface=""
    bcm_reason=""
    tx_lock=""
    tx_ign=""
    if [ ! -f "$BCM_TX_FILE" ]; then
        bcm_reason="waiting_for_bridge"
        return 1
    fi
    while IFS='=' read -r k v; do
        case "$k" in
            ok) bcm_ok="$v" ;;
            boot_id) bcm_boot="$v" ;;
            fp) bcm_fp="$v" ;;
            iface) bcm_iface="$v" ;;
            tx_lock) tx_lock="$v" ;;
            tx_ign) tx_ign="$v" ;;
            reason) bcm_reason="$v" ;;
        esac
    done < "$BCM_TX_FILE" 2>/dev/null

    if [ "$bcm_ok" != "1" ]; then
        [ -z "$bcm_reason" ] && bcm_reason="verify_failed"
        return 1
    fi
    if [ "$bcm_iface" != "com.hkmc.bcm.IBCMService" ]; then
        bcm_reason="bad_iface"
        return 1
    fi
    if [ -n "$CUR_FP" ] && [ "$bcm_fp" != "$CUR_FP" ]; then
        bcm_reason="stale_firmware_fp"
        return 1
    fi
    if [ -n "$CUR_BOOT_ID" ] && [ "$bcm_boot" != "$CUR_BOOT_ID" ]; then
        bcm_reason="stale_boot_id"
        return 1
    fi
    if ! is_pos_int "$tx_lock" || ! is_pos_int "$tx_ign"; then
        bcm_reason="invalid_tx_codes"
        return 1
    fi
    bcm_ready=1
    return 0
}

# Initialize state
prev_ign="-1"
ign_off_since=0
door_opened_after_off=0
door_closed_since=0
cabin_seq_at_off=""
all_seq_at_off=""
wait_phone_logged=0
locked_this_cycle=0
cycle_done_state="locked"
session_phone="none"
last_wifi_ip="none"
wifi_fail_streak=0
last_ign_off_hb=0
svc_check_tick=0
bcm_ready=0
last_bcm_warn=""
bcm_verified_logged=0

if [ "$ALLOW_TIMER_FALLBACK" = "1" ]; then
    log_msg "autolock-daemon started (v1.7.2-timer)"
else
    log_msg "autolock-daemon started (v1.7.2)"
fi

# Ensure Android bridge service is running so BCM verification, door/ign state & BT stay updated
am startservice -n com.gen5w.autolock/.AutoLockBridgeService >/dev/null 2>&1 || true

while true; do
    now=$(date +%s 2>/dev/null)
    [ -z "$now" ] && now=0

    svc_check_tick=$((svc_check_tick + 1))
    if [ "$svc_check_tick" -ge 15 ]; then
        svc_check_tick=0
        if ! ps 2>/dev/null | grep "com\.gen5w\.autolock" >/dev/null; then
            am startservice -n com.gen5w.autolock/.AutoLockBridgeService >/dev/null 2>&1 || true
        fi
    fi

    enabled=""
    delay=""
    ignore_hatch=""
    use_wifi=""
    use_bt=""
    use_timer=""
    [ -f "$CFG_ENABLED" ] && read -r enabled < "$CFG_ENABLED" 2>/dev/null
    [ -f "$CFG_DELAY" ] && read -r delay < "$CFG_DELAY" 2>/dev/null
    [ -f "$CFG_IGNORE_HATCH" ] && read -r ignore_hatch < "$CFG_IGNORE_HATCH" 2>/dev/null
    [ -f "$CFG_USE_WIFI" ] && read -r use_wifi < "$CFG_USE_WIFI" 2>/dev/null
    [ -f "$CFG_USE_BT" ] && read -r use_bt < "$CFG_USE_BT" 2>/dev/null
    case "$enabled" in 1) enabled=1 ;; *) enabled=0 ;; esac
    case "$ignore_hatch" in 0) ignore_hatch=0 ;; *) ignore_hatch=1 ;; esac
    case "$use_wifi" in 0) use_wifi=0 ;; *) use_wifi=1 ;; esac
    case "$use_bt" in 0) use_bt=0 ;; *) use_bt=1 ;; esac
    if [ "$ALLOW_TIMER_FALLBACK" = "1" ]; then
        [ -f "$CFG_USE_TIMER" ] && read -r use_timer < "$CFG_USE_TIMER" 2>/dev/null
        case "$use_timer" in 1) use_timer=1 ;; *) use_timer=0 ;; esac
        if [ "$use_wifi" = "0" ] && [ "$use_bt" = "0" ] && [ "$use_timer" = "0" ]; then
            use_wifi=1
            use_bt=1
            echo "1" > "$CFG_USE_WIFI" 2>/dev/null
            echo "1" > "$CFG_USE_BT" 2>/dev/null
        fi
    else
        # Standard edition: always force use_timer=0 and require at least one phone trigger
        use_timer=0
        if [ "$use_wifi" = "0" ] && [ "$use_bt" = "0" ]; then
            use_wifi=1
            use_bt=1
            echo "1" > "$CFG_USE_WIFI" 2>/dev/null
            echo "1" > "$CFG_USE_BT" 2>/dev/null
        fi
    fi
    case "$delay" in ''|*[!0-9]*) delay=10 ;; esac
    [ "$delay" -lt 5 ] && delay=5
    [ "$delay" -gt 20 ] && delay=20

    # Poll Wi-Fi Direct peer reachability only when Wi-Fi trigger is enabled
    if [ "$use_wifi" = "1" ]; then
        wifi_res=$(check_wifi_peer "$last_wifi_ip")
        set -- $wifi_res
        wifi_conn="$1"
        wifi_ms="$2"
        wifi_ip="$3"
        echo "$wifi_conn $wifi_ms $wifi_ip" > "$WIFI_STATE_FILE.tmp"
        chmod 666 "$WIFI_STATE_FILE.tmp" 2>/dev/null
        mv "$WIFI_STATE_FILE.tmp" "$WIFI_STATE_FILE" 2>/dev/null

        if [ "$wifi_conn" = "1" ]; then
            wifi_fail_streak=0
            last_wifi_ip="$wifi_ip"
        else
            wifi_fail_streak=$((wifi_fail_streak + 1))
        fi
    else
        wifi_conn=0
        wifi_ms=0
        wifi_ip="disabled"
        wifi_fail_streak=99
        echo "0 0 disabled" > "$WIFI_STATE_FILE.tmp"
        chmod 666 "$WIFI_STATE_FILE.tmp" 2>/dev/null
        mv "$WIFI_STATE_FILE.tmp" "$WIFI_STATE_FILE" 2>/dev/null
    fi

    bt_conn=0
    if [ "$use_bt" = "1" ]; then
        bt_raw=""
        [ -f "$BT_CONN_FILE" ] && read -r bt_raw < "$BT_CONN_FILE" 2>/dev/null
        case "$bt_raw" in 1) bt_conn=1 ;; *) bt_conn=0 ;; esac
    fi

    # Require fresh, boot+firmware-scoped BCM AIDL verification from AutoLockBridgeService.
    # Fail closed: never invoke any BCM transaction code unless verified on this boot.
    load_verified_bcm
    if [ "$bcm_ready" != "1" ]; then
        if [ "$bcm_reason" != "$last_bcm_warn" ]; then
            last_bcm_warn="$bcm_reason"
            log_msg "BCM_UNVERIFIED: Refusing BCM calls (reason=$bcm_reason)"
        fi
        bcm_state="bcm_unverified"
        [ "$bcm_ok" = "0" ] && bcm_state="bcm_incompatible"
        {
            echo "ign=0"
            echo "enabled=$enabled"
            echo "delay=$delay"
            echo "ignore_hatch=$ignore_hatch"
            echo "use_wifi=$use_wifi"
            echo "use_bt=$use_bt"
            echo "use_timer=$use_timer"
            echo "phone=none"
            echo "wifi=$wifi_conn"
            echo "bt=$bt_conn"
            echo "locked=0"
            echo "bcm_ok=0"
            echo "state=$bcm_state"
            echo "updated=$now"
        } > "$STATUS_FILE.tmp"
        chmod 666 "$STATUS_FILE.tmp" 2>/dev/null
        mv "$STATUS_FILE.tmp" "$STATUS_FILE" 2>/dev/null
        sleep 1
        continue
    fi
    if [ "$bcm_verified_logged" = "0" ]; then
        bcm_verified_logged=1
        last_bcm_warn=""
        log_msg "BCM_VERIFIED: Using resolved IBCMService codes (tx_lock=$tx_lock, tx_ign=$tx_ign)"
    fi

    # Read IGN status: prefer app-side ign_state (onIgnitionChanged + typed getIGNStatus).
    # Only fall back to root service call with the verified tx_ign and strict Parcel matching.
    ign_found=0
    if [ -f "$IGN_STATE_FILE" ]; then
        ign_f_val=""
        ign_f_ts=""
        ign_f_src=""
        ign_f_boot=""
        read -r ign_f_val ign_f_ts ign_f_src ign_f_boot < "$IGN_STATE_FILE" 2>/dev/null
        if [ "$ign_f_val" = "0" ] || [ "$ign_f_val" = "1" ]; then
            if [ -z "$CUR_BOOT_ID" ] || [ "$ign_f_boot" = "$CUR_BOOT_ID" ]; then
                case "$ign_f_ts" in
                    ''|*[!0-9]*) ign_age=9999 ;;
                    *) ign_age=$((now - ign_f_ts)) ;;
                esac
                if [ "$ign_f_src" = "cb" ] || [ "$ign_age" -le 15 ]; then
                    ign="$ign_f_val"
                    ign_found=1
                fi
            fi
        fi
    fi
    if [ "$ign_found" = "0" ]; then
        ign_raw=$(service call com.hkmc.micom.bcm "$tx_ign" 2>&1)
        case "$ign_raw" in
            *"Result: Parcel(00000000 00000001"*) ign=1 ;;
            *"Result: Parcel(00000000 00000000"*) ign=0 ;;
            *)
                if [ "$prev_ign" != "-1" ]; then
                    ign="$prev_ign"
                else
                    ign=0
                fi
                ;;
        esac
    fi

    # Keep active session phone updated while IGN is ON (priority: Wi-Fi > BT, with 5s Wi-Fi hysteresis)
    if [ "$ign" = "1" ]; then
        if [ "$use_wifi" = "1" ] && [ "$wifi_conn" = "1" ]; then
            session_phone="wifi"
        elif [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
            if [ "$session_phone" != "wifi" ] || [ "$use_wifi" = "0" ] || [ "$wifi_fail_streak" -ge 5 ]; then
                session_phone="bt"
            fi
        else
            if [ "$session_phone" = "wifi" ] && { [ "$use_wifi" = "0" ] || [ "$wifi_fail_streak" -ge 5 ]; }; then
                session_phone="none"
            elif [ "$session_phone" = "bt" ]; then
                session_phone="none"
            fi
        fi
    fi

    # Read door_state ("<any_cabin_open> <all_cabin_closed> <trunk_open> [cabin_seq] [all_seq]")
    any_c=0
    all_c=1
    trunk_o=0
    cabin_seq=""
    all_seq=""
    if [ -f "$DOOR_FILE" ]; then
        read -r any_c all_c trunk_o cabin_seq all_seq < "$DOOR_FILE" 2>/dev/null
    fi
    compute_door_flags "$any_c" "$all_c" "$trunk_o" "$ignore_hatch"

    # Detect IGN transitions
    if [ "$prev_ign" = "1" ] && [ "$ign" = "0" ]; then
        ign_off_since="$now"
        door_opened_after_off=0
        door_closed_since=0
        cabin_seq_at_off="$cabin_seq"
        all_seq_at_off="$all_seq"
        wait_phone_logged=0
        locked_this_cycle=0
        cycle_done_state="locked"
        if [ "$use_wifi" = "1" ] && [ "$wifi_conn" = "1" ]; then
            session_phone="wifi"
        elif [ "$session_phone" = "wifi" ] && { [ "$use_wifi" = "0" ] || [ "$wifi_fail_streak" -ge 5 ]; }; then
            if [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
                session_phone="bt"
            else
                session_phone="none"
            fi
        elif [ "$session_phone" != "wifi" ] && [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
            session_phone="bt"
        elif [ "$session_phone" = "bt" ] && { [ "$use_bt" = "0" ] || [ "$bt_conn" = "0" ]; }; then
            session_phone="none"
        fi
        log_msg "EVENT: IGN turned OFF (enabled=$enabled, delay=${delay}s, ignore_hatch=$ignore_hatch, triggers=${use_wifi}/${use_bt}/${use_timer}, phone=$session_phone, wifi=$wifi_conn, bt=$bt_conn)"
    elif [ "$prev_ign" = "0" ] && [ "$ign" = "1" ]; then
        ign_off_since=0
        door_opened_after_off=0
        door_closed_since=0
        cabin_seq_at_off=""
        all_seq_at_off=""
        wait_phone_logged=0
        locked_this_cycle=0
        cycle_done_state="locked"
        session_phone="none"
        if [ "$use_wifi" = "1" ] && [ "$wifi_conn" = "1" ]; then
            session_phone="wifi"
        elif [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
            session_phone="bt"
        fi
        # Keep local log bounded (~200 lines max, without requiring external tail)
        trim_log
        log_msg "EVENT: IGN turned ON (phone=$session_phone)"
    fi
    prev_ign="$ign"

    # Read lock_state ("<all_locked> <drv_u> <pas_u> <rl_u> <rr_u>", where 0=locked 1=unlocked per door)
    all_locked=0
    drv_u=1
    pas_u=1
    rl_u=1
    rr_u=1
    if [ -f "$LOCK_STATE_FILE" ]; then
        read -r all_locked drv_u pas_u rl_u rr_u < "$LOCK_STATE_FILE" 2>/dev/null
    fi
    [ -z "$all_locked" ] && all_locked=0

    # State machine when IGN is OFF
    countdown_str="idle"
    if [ "$ign" = "0" ] && [ "$ign_off_since" -gt 0 ]; then
        ign_elapsed=$((now - ign_off_since))

        # Re-arm if a monitored door physically opens after a completed lock/skip cycle while IGN stays OFF
        if [ "$enabled" = "1" ] && [ "$locked_this_cycle" = "1" ] && [ "$eff_any" = "1" ]; then
            locked_this_cycle=0
            door_opened_after_off=1
            door_closed_since=0
            wait_phone_logged=0
            if [ "$use_wifi" = "1" ] && [ "$wifi_conn" = "1" ]; then
                session_phone="wifi"
            elif [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
                session_phone="bt"
            else
                session_phone="none"
            fi
            log_msg "EVENT: Door opened after cycle completed -> re-arming (phone=$session_phone, triggers=${use_wifi}/${use_bt}/${use_timer}, ignore_hatch=$ignore_hatch, trunk=$trunk_o)"
        fi

        # Reconcile session_phone with currently enabled triggers during exit / countdown
        if [ "$locked_this_cycle" = "0" ]; then
            if [ "$session_phone" = "wifi" ] && [ "$use_wifi" = "0" ]; then
                if [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
                    session_phone="bt"
                else
                    session_phone="none"
                fi
            elif [ "$session_phone" = "bt" ] && [ "$use_bt" = "0" ]; then
                session_phone="none"
            fi
            if [ "$use_wifi" = "1" ] && [ "$wifi_conn" = "1" ]; then
                session_phone="wifi"
            elif [ "$session_phone" = "none" ] && [ "$use_bt" = "1" ] && [ "$bt_conn" = "1" ]; then
                session_phone="bt"
            fi
        fi

        if [ "$ignore_hatch" = "1" ]; then
            eff_seq="$cabin_seq"
            eff_seq_at_off="$cabin_seq_at_off"
        else
            eff_seq="$all_seq"
            eff_seq_at_off="$all_seq_at_off"
        fi

        if [ "$enabled" = "1" ] && [ "$locked_this_cycle" = "0" ]; then
            if [ "$eff_any" = "1" ]; then
                if [ "$door_opened_after_off" = "0" ]; then
                    log_msg "EVENT: Door opened after IGN OFF (ignore_hatch=$ignore_hatch, trunk=$trunk_o)"
                elif [ "$door_closed_since" != "0" ]; then
                    log_msg "EVENT: Door re-opened -> resetting countdown (ignore_hatch=$ignore_hatch, trunk=$trunk_o)"
                fi
                door_opened_after_off=1
                door_closed_since=0
                wait_phone_logged=0
                countdown_str="door_open"
            elif [ "$door_opened_after_off" = "0" ] && [ -n "$eff_seq" ] && [ -n "$eff_seq_at_off" ] && [ "$eff_seq" != "$eff_seq_at_off" ]; then
                door_opened_after_off=1
                door_closed_since="$now"
                log_msg "EVENT: Rapid door open/close detected via seq ($eff_seq_at_off -> $eff_seq) -> starting ${delay}s countdown (phone=$session_phone)"
                countdown_str="locking_in_${delay}s"
            elif [ "$door_opened_after_off" = "0" ]; then
                countdown_str="wait_door_open (+${ign_elapsed}s)"
            elif [ "$eff_closed" != "1" ]; then
                door_closed_since=0
                countdown_str="wait_all_closed"
            else
                if [ "$door_closed_since" = "0" ]; then
                    door_closed_since="$now"
                    log_msg "EVENT: Last door closed -> starting ${delay}s countdown (phone=$session_phone, ignore_hatch=$ignore_hatch)"
                fi
                elapsed=$((now - door_closed_since))
                rem=$((delay - elapsed))
                if [ "$rem" -le 0 ]; then
                    if [ "$session_phone" = "none" ] && { [ "$ALLOW_TIMER_FALLBACK" != "1" ] || [ "$use_timer" != "1" ]; }; then
                        log_msg "SKIP_LOCK: No enabled phone detected at +${elapsed}s (phone required; triggers=${use_wifi}/${use_bt}/${use_timer}, wifi=$wifi_conn, bt=$bt_conn)"
                        locked_this_cycle=1
                        cycle_done_state="skipped_no_phone"
                        countdown_str="skipped_no_phone_+${elapsed}s"
                    else
                        phone_ready=1
                        if [ "$session_phone" = "wifi" ] && [ "$wifi_fail_streak" -lt 2 ]; then
                            phone_ready=0
                            countdown_str="wait_wifi_drop (ping=${wifi_ms}ms, fail=${wifi_fail_streak}/2)"
                            if [ "$wait_phone_logged" = "0" ]; then
                                log_msg "WAIT_PHONE: Timer elapsed (+${elapsed}s); waiting for Wi-Fi Direct drop (ip=$wifi_ip, ping=${wifi_ms}ms)"
                                wait_phone_logged=1
                            fi
                        elif [ "$session_phone" = "bt" ] && [ "$bt_conn" = "1" ]; then
                            phone_ready=0
                            countdown_str="wait_bt_drop"
                            if [ "$wait_phone_logged" = "0" ]; then
                                log_msg "WAIT_PHONE: Timer elapsed (+${elapsed}s); waiting for Bluetooth disconnect"
                                wait_phone_logged=1
                            fi
                        fi

                        if [ "$phone_ready" = "1" ]; then
                            any_now=""
                            all_now=""
                            trunk_now=""
                            seq_rest=""
                            if [ -f "$DOOR_FILE" ]; then
                                read -r any_now all_now trunk_now seq_rest < "$DOOR_FILE" 2>/dev/null
                            fi
                            if [ -z "$any_now" ] || [ -z "$all_now" ]; then
                                log_msg "SKIP_LOCK: Door state unavailable at final check"
                                door_closed_since=0
                                countdown_str="aborted_door_unavail"
                            else
                                compute_door_flags "$any_now" "$all_now" "$trunk_now" "$ignore_hatch"
                                all_locked_now=0
                                drv_u_now=1
                                pas_u_now=1
                                rl_u_now=1
                                rr_u_now=1
                                if [ -f "$LOCK_STATE_FILE" ]; then
                                    read -r all_locked_now drv_u_now pas_u_now rl_u_now rr_u_now < "$LOCK_STATE_FILE" 2>/dev/null
                                fi
                                if [ "$eff_closed" != "1" ]; then
                                    log_msg "SKIP_LOCK: Door/hatch open at final check (all_c=$all_now, trunk=$trunk_now)"
                                    door_closed_since=0
                                    countdown_str="aborted_door_open"
                                elif [ "$all_locked_now" = "1" ]; then
                                    log_msg "SKIP_LOCK: Doors already locked at +${elapsed}s (lock=${drv_u_now}/${pas_u_now}/${rl_u_now}/${rr_u_now}, phone=$session_phone)"
                                    locked_this_cycle=1
                                    cycle_done_state="already_locked"
                                    countdown_str="already_locked_at_+${elapsed}s"
                                else
                                    log_msg "ACTION: Locking doors at +${elapsed}s (tx_lock=$tx_lock, phone=$session_phone, triggers=${use_wifi}/${use_bt}/${use_timer}, wifi_fail=$wifi_fail_streak, bt=$bt_conn, trunk=$trunk_now, ignore_hatch=$ignore_hatch, lock=${drv_u_now}/${pas_u_now}/${rl_u_now}/${rr_u_now})"
                                    res=$(service call com.hkmc.micom.bcm "$tx_lock" i32 1 2>&1 | one_line)
                                    log_msg "RESULT: lockDoor(true) [tx=$tx_lock] -> $res"
                                    # Post-lock physical confirmation: wait up to 3s for BCM lock_state to confirm all doors locked
                                    confirmed_lock=0
                                    v_sec=0
                                    while [ "$v_sec" -lt 3 ]; do
                                        sleep 1
                                        v_sec=$((v_sec + 1))
                                        all_locked_chk=0
                                        drv_u_chk=1
                                        pas_u_chk=1
                                        rl_u_chk=1
                                        rr_u_chk=1
                                        if [ -f "$LOCK_STATE_FILE" ]; then
                                            read -r all_locked_chk drv_u_chk pas_u_chk rl_u_chk rr_u_chk < "$LOCK_STATE_FILE" 2>/dev/null
                                        fi
                                        if [ "$all_locked_chk" = "1" ]; then
                                            confirmed_lock=1
                                            all_locked=1
                                            drv_u="$drv_u_chk"
                                            pas_u="$pas_u_chk"
                                            rl_u="$rl_u_chk"
                                            rr_u="$rr_u_chk"
                                            break
                                        fi
                                    done
                                    locked_this_cycle=1
                                    if [ "$confirmed_lock" = "1" ]; then
                                        log_msg "CONFIRMED: Doors physically locked at +${v_sec}s (lock=${drv_u}/${pas_u}/${rl_u}/${rr_u})"
                                        cycle_done_state="locked"
                                        countdown_str="locked_at_+${elapsed}s"
                                    else
                                        log_msg "WARN: lockDoor(true) returned but doors remain UNLOCKED after 3s (lock=${drv_u_chk}/${pas_u_chk}/${rl_u_chk}/${rr_u_chk}) - vehicle BCM/IBU may not accept AVN lockDoor"
                                        cycle_done_state="lock_unconfirmed"
                                        countdown_str="lock_unconfirmed_+${elapsed}s"
                                    fi
                                fi
                            fi
                        fi
                    fi
                else
                    countdown_str="locking_in_${rem}s"
                fi
            fi
        elif [ "$locked_this_cycle" = "1" ]; then
            countdown_str="$cycle_done_state"
        else
            countdown_str="ign_off_+${ign_elapsed}s (disabled)"
        fi

        if [ "$((now - last_ign_off_hb))" -ge 10 ]; then
            last_ign_off_hb="$now"
            log_msg "HEARTBEAT: state=$countdown_str phone=$session_phone triggers=${use_wifi}/${use_bt}/${use_timer} wifi=$wifi_conn(${wifi_ms}ms) bt=$bt_conn doors=${any_c}/${all_c}/${trunk_o} lock=${all_locked}(${drv_u}/${pas_u}/${rl_u}/${rr_u})"
        fi
    fi

    {
        echo "ign=$ign"
        echo "enabled=$enabled"
        echo "delay=$delay"
        echo "ignore_hatch=$ignore_hatch"
        echo "use_wifi=$use_wifi"
        echo "use_bt=$use_bt"
        echo "use_timer=$use_timer"
        echo "phone=$session_phone"
        echo "wifi=$wifi_conn"
        echo "bt=$bt_conn"
        echo "locked=$all_locked"
        echo "bcm_ok=1"
        echo "state=$countdown_str"
        echo "updated=$now"
    } > "$STATUS_FILE.tmp"
    chmod 666 "$STATUS_FILE.tmp" 2>/dev/null
    mv "$STATUS_FILE.tmp" "$STATUS_FILE" 2>/dev/null

    sleep 1
done

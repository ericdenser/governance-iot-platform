#!/bin/sh
# Builds the portable core for this PC and runs it against a simulated board.
# Needs g++ and the ESP-IDF sources only for cJSON: IDF_PATH or CJSON_DIR.
# SAN=address,undefined builds with those sanitizers; JOBS=n runs n scenarios at once (default 1).
set -e
cd "$(dirname "$0")/.."
CJSON_DIR="${CJSON_DIR:-${IDF_PATH:?set IDF_PATH or CJSON_DIR}/components/json/cJSON}"
APP=../FIRM_OPERATIONAL_MQTT_PROTOBUFF/components
OUT="${TMPDIR:-/tmp}/gov_core_host"
mkdir -p "$OUT"
SANFLAGS="${SAN:+-g -O1 -fno-omit-frame-pointer -fsanitize=$SAN -fno-sanitize-recover=all}"

INC="-I governance_core/include -I governance_core/src -I gov_port_posix -I $CJSON_DIR \
     -I $APP/nanopb -I $APP/device_status -I $APP/device_error -I $APP/device_telemetry"

gcc -c -w $SANFLAGS $INC "$CJSON_DIR/cJSON.c" -o "$OUT/cJSON.o"
for c in $APP/nanopb/pb_common.c $APP/nanopb/pb_encode.c \
         $APP/device_status/device_status.pb.c $APP/device_error/device_error.pb.c \
         $APP/device_telemetry/device_telemetry.pb.c; do
    gcc -c -w $SANFLAGS $INC "$c" -o "$OUT/$(basename "$c").o"
done

g++ -std=c++17 -Wall -Wextra -Wno-missing-field-initializers $SANFLAGS $INC \
    governance_core/src/*.cpp gov_port_posix/gov_port_posix.cpp test/test_core.cpp \
    "$OUT"/*.o -lpthread -o "$OUT/test_core"
g++ -std=c++17 -Wall -Wextra -Wno-missing-field-initializers $SANFLAGS $INC \
    governance_core/src/*.cpp gov_port_posix/gov_port_posix.cpp test/test_units.cpp \
    "$OUT"/*.o -lpthread -o "$OUT/test_units"

# One process per scenario; each one's output is printed whole when it ends
run_all() {
    bin="$1"; shift
    printf '%s\n' "$@" | xargs -P "${JOBS:-1}" -I{} sh -c \
        '"$1" "$2" > "$1.$2.log" 2>&1; rc=$?; cat "$1.$2.log"; [ $rc -eq 0 ]' _ "$bin" {} || fail=1
}

fail=0
run_all "$OUT/test_units" sensor_kernel sensor_flags slot_ring identity_copy \
         threads_token threads_stored_errors threads_sensors
run_all "$OUT/test_core" badport full minimal nohttp cycle platform platform_overlap platform_dedupe \
         boot_timeout_operational boot_timeout_stuck watched locks_at_start buffer_outage \
         reading_time no_clock no_clock_age backup_fallback backup_unused backup_resolved no_backup \
         backup_cycle backup_cycle_next_wake backup_runtime backup_runtime_return backup_runtime_both_down wifi_set wifi_set_invalid wifi_set_escaped \
         wifi_switch_request wifi_switch_twice wifi_switch_no_backup wifi_switch_success wifi_switch_bad_wifi \
         wifi_switch_no_broker wifi_switch_after_broker_timeout wifi_switch_after_reboot wifi_switch_swap_interrupted \
         platform_down_boot platform_down_cycle platform_down_new_image kc_down_cached_token \
         no_wifi_boot no_wifi_cycle \
         flash_ring_order flash_ring_reboot flash_ring_full flash_ring_power_cut flash_ring_corrupt flash_ring_laps \
         flash_previous_boot flash_cycle_offline flash_cycle_drain \
         platform_stored platform_incomplete platform_request platform_invalid platform_busy platform_busy_wifi platform_busy_unconfirmed platform_success platform_no_keycloak platform_secret_refused \
         platform_no_broker platform_after_no_token platform_after_no_broker platform_after_reboot platform_commit_interrupted platform_no_wifi platform_cycle platform_cycle_no_wifi \
         identity_restored identity_unreadable identity_follows_wifi_set \
         unknown_command update_empty_version update_while_downloading jwt_refresh_gap token_reused_on_reconnect \
         http_error_resolved http_error_from_earlier_boot http_error_cycle
[ $fail -eq 0 ] && echo "ALL PASSED" || { echo "SOME FAILED"; exit 1; }

# Linux firmware (Raspberry Pi and similar). Needs:
#   sudo apt install g++ make libmosquitto-dev libcurl4-openssl-dev libcjson-dev
# CJSON_DIR can point to a folder with cJSON.c/cJSON.h instead of the system package.

CORE := ../governance_core
PB   := ../../FIRM_OPERATIONAL_MQTT_PROTOBUFF/components
OUT  ?= build

INC := -I $(CORE)/include -I $(CORE)/src -I . \
       -I $(PB)/nanopb -I $(PB)/device_status -I $(PB)/device_error -I $(PB)/device_telemetry

ifdef CJSON_DIR
INC      += -I $(CJSON_DIR)
C_SRCS   := $(CJSON_DIR)/cJSON.c
else
INC      += -I /usr/include/cjson
LDLIBS   += -lcjson
endif

C_SRCS += $(PB)/nanopb/pb_common.c $(PB)/nanopb/pb_encode.c \
          $(PB)/device_status/device_status.pb.c $(PB)/device_error/device_error.pb.c \
          $(PB)/device_telemetry/device_telemetry.pb.c
CXX_SRCS := $(wildcard $(CORE)/src/*.cpp) gov_port_linux.cpp gov_sensor_script.cpp main.cpp

LDLIBS += -lmosquitto -lcurl -lpthread
CXXFLAGS += -std=c++17 -O2 -Wall -Wextra -Wno-missing-field-initializers

C_OBJS   := $(patsubst %.c,$(OUT)/%.o,$(notdir $(C_SRCS)))
CXX_OBJS := $(patsubst %.cpp,$(OUT)/%.o,$(notdir $(CXX_SRCS)))
VPATH    := $(sort $(dir $(C_SRCS) $(CXX_SRCS)))

$(OUT)/gov-linux: $(C_OBJS) $(CXX_OBJS)
	$(CXX) $^ $(LDFLAGS) $(LDLIBS) -o $@

$(OUT)/%.o: %.c | $(OUT)
	$(CC) -c -w $(INC) $(CFLAGS) $< -o $@

$(OUT)/%.o: %.cpp | $(OUT)
	$(CXX) -c $(CXXFLAGS) $(INC) $< -o $@

$(OUT):
	mkdir -p $(OUT)

.PHONY: clean
clean:
	rm -rf "$(OUT)"

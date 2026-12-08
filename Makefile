# StarPulse QNX — native QNX SDP 8.0 cross-compile (C++17, x86_64)
# Load the SDP environment first (Windows):
#   C:\Users\pinar\qnx800\qnxsdp-env.bat
# Then:  make
# Deploy: make deploy QNX_IP=<address from mkqnximage --getip>

CXX      := q++
CXXFLAGS := -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common
# io-sock BSD sockets live in libsocket on QNX 8.0 (pthreads are in libc)
STARLINK_RM_LIBS := -lsocket
VEHICLE_RM_LIBS  := -lsocket
# outage_monitor logs incidents to slogger2 (libslog2). Build with SLOG2=0
# to drop the slogger2 dependency (stderr logging only).
SLOG2 ?= 1
ifeq ($(SLOG2),0)
OUTAGE_MONITOR_DEFS := -DSTARPULSE_NO_SLOG2
OUTAGE_MONITOR_LIBS := -lsocket
else
OUTAGE_MONITOR_DEFS :=
OUTAGE_MONITOR_LIBS := -lsocket -lslog2
endif

BIN_DIR      := bin
STARLINK_RM  := $(BIN_DIR)/starlink_rm
JITTER_BENCH := $(BIN_DIR)/jitter_bench
RT_PATH_BENCH := $(BIN_DIR)/rt_path_bench
VEHICLE_RM   := $(BIN_DIR)/vehicle_rm
OUTAGE_MONITOR := $(BIN_DIR)/outage_monitor

QNX_USER ?= root
SSH_OPTS ?= -c aes128-ctr -o MACs=hmac-sha2-256
QNX_DEST ?= /tmp/starpulse

.PHONY: all bench clean deploy

# rt_path_bench is last so a problem building it never blocks the services.
all: $(JITTER_BENCH) $(STARLINK_RM) $(VEHICLE_RM) $(OUTAGE_MONITOR) $(RT_PATH_BENCH)

# Just the real-time benchmark: make bench
bench: $(RT_PATH_BENCH)

$(BIN_DIR):
ifeq ($(OS),Windows_NT)
	@if not exist $(BIN_DIR) mkdir $(BIN_DIR)
else
	@mkdir -p $(BIN_DIR)
endif

STARLINK_RM_SRCS := src/starlink_rm/main.cpp src/starlink_rm/starlink_grpc.cpp
STARLINK_RM_HDRS := src/starlink_rm/starlink_grpc.hpp src/starlink_rm/proto_wire.hpp \
                    src/common/qnx_timing.hpp src/common/ipc_protocol.hpp src/common/rt_sched.hpp

$(STARLINK_RM): $(STARLINK_RM_SRCS) $(STARLINK_RM_HDRS) | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ $(STARLINK_RM_SRCS) $(STARLINK_RM_LIBS)

$(JITTER_BENCH): src/bench/jitter_bench.cpp src/common/qnx_timing.hpp src/common/ipc_protocol.hpp | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ src/bench/jitter_bench.cpp

$(RT_PATH_BENCH): src/bench/rt_path_bench.cpp src/common/qnx_timing.hpp src/common/ipc_protocol.hpp \
                  src/common/rt_sched.hpp | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ src/bench/rt_path_bench.cpp

$(VEHICLE_RM): src/vehicle_rm/main.cpp src/common/mini_json.hpp src/common/ipc_protocol.hpp \
               src/common/rt_sched.hpp | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ src/vehicle_rm/main.cpp $(VEHICLE_RM_LIBS)

$(OUTAGE_MONITOR): src/outage_monitor/main.cpp src/outage_monitor/dashboard_html.hpp src/common/mini_json.hpp src/common/qnx_timing.hpp \
                   src/common/ipc_protocol.hpp src/common/rt_sched.hpp src/outage_monitor/capture_select.hpp | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) $(OUTAGE_MONITOR_DEFS) -o $@ src/outage_monitor/main.cpp $(OUTAGE_MONITOR_LIBS)

deploy: all
ifndef QNX_IP
	$(error Set QNX_IP to the VM address from `mkqnximage --getip`, e.g. make deploy QNX_IP=192.168.56.101)
endif
	ssh $(SSH_OPTS) $(QNX_USER)@$(QNX_IP) "mkdir -p $(QNX_DEST)"
	scp $(SSH_OPTS) $(STARLINK_RM) $(JITTER_BENCH) $(VEHICLE_RM) $(OUTAGE_MONITOR) $(RT_PATH_BENCH) $(QNX_USER)@$(QNX_IP):$(QNX_DEST)/

clean:
ifeq ($(OS),Windows_NT)
	@if exist $(BIN_DIR) rmdir /s /q $(BIN_DIR)
else
	@rm -rf $(BIN_DIR)
endif

# StarPulse QNX — native QNX SDP 8.0 cross-compile (C++17, x86_64)
# Load the SDP environment first (Windows):
#   C:\Users\pinar\qnx800\qnxsdp-env.bat
# Then:  make
# Deploy: make deploy QNX_IP=<address from mkqnximage --getip>

CXX      := q++
CXXFLAGS := -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common
# io-sock BSD sockets live in libsocket on QNX 8.0 (pthreads are in libc)
STARLINK_RM_LIBS := -lsocket

BIN_DIR      := bin
STARLINK_RM  := $(BIN_DIR)/starlink_rm
JITTER_BENCH := $(BIN_DIR)/jitter_bench

QNX_USER ?= root
SSH_OPTS ?= -c aes128-ctr -o MACs=hmac-sha2-256
QNX_DEST ?= /tmp/starpulse

.PHONY: all clean deploy

all: $(STARLINK_RM) $(JITTER_BENCH)

$(BIN_DIR):
ifeq ($(OS),Windows_NT)
	@if not exist $(BIN_DIR) mkdir $(BIN_DIR)
else
	@mkdir -p $(BIN_DIR)
endif

STARLINK_RM_SRCS := src/starlink_rm/main.cpp src/starlink_rm/starlink_grpc.cpp
STARLINK_RM_HDRS := src/starlink_rm/starlink_grpc.hpp src/starlink_rm/proto_wire.hpp \
                    src/common/qnx_timing.hpp src/common/ipc_protocol.hpp

$(STARLINK_RM): $(STARLINK_RM_SRCS) $(STARLINK_RM_HDRS) | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ $(STARLINK_RM_SRCS) $(STARLINK_RM_LIBS)

$(JITTER_BENCH): src/bench/jitter_bench.cpp src/common/qnx_timing.hpp src/common/ipc_protocol.hpp | $(BIN_DIR)
	$(CXX) $(CXXFLAGS) -o $@ src/bench/jitter_bench.cpp

deploy: all
ifndef QNX_IP
	$(error Set QNX_IP to the VM address from `mkqnximage --getip`, e.g. make deploy QNX_IP=192.168.56.101)
endif
	ssh $(SSH_OPTS) $(QNX_USER)@$(QNX_IP) "mkdir -p $(QNX_DEST)"
	scp $(SSH_OPTS) $(STARLINK_RM) $(JITTER_BENCH) $(QNX_USER)@$(QNX_IP):$(QNX_DEST)/

clean:
ifeq ($(OS),Windows_NT)
	@if exist $(BIN_DIR) rmdir /s /q $(BIN_DIR)
else
	@rm -rf $(BIN_DIR)
endif

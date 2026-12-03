#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// starlink_rm — QNX 8.0 resource manager mounting /dev/starlink
//
// Day 1: genuine resmgr skeleton with io_read. Until the live Starlink Mini
// gRPC poller is attached, reads return an explicit disconnected state —
// never synthetic latency, throughput, SNR, or obstruction numbers.

#include <cerrno>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/iofunc.h>
#include <sys/dispatch.h>
#include <sys/neutrino.h>

#include "ipc_protocol.hpp"

namespace {

// Explicit waiting state only. Numeric dish fields are omitted on purpose
// so a disconnected read can never be mistaken for live telemetry.
constexpr const char kAwaitingDishJson[] =
    "{\"connected\":false,\"status\":\"awaiting_live_dish\"}\n";

resmgr_connect_funcs_t g_connect_funcs{};
resmgr_io_funcs_t g_io_funcs{};
iofunc_attr_t g_attr{};

const char* current_payload() noexcept {
    // Future live gRPC snapshots will be returned here only after a real
    // dish session has been established. Day 1 has no live session yet.
    return kAwaitingDishJson;
}

std::size_t current_payload_size() noexcept {
    return sizeof(kAwaitingDishJson) - 1;  // exclude trailing NUL
}

}  // namespace

extern "C" int io_read(resmgr_context_t* ctp, io_read_t* msg, RESMGR_OCB_T* ocb);

extern "C" int io_read(resmgr_context_t* ctp, io_read_t* msg, RESMGR_OCB_T* ocb) {
    int status = EOK;
    if ((status = iofunc_read_verify(ctp, msg, ocb, nullptr)) != EOK) {
        return status;
    }

    if ((msg->i.xtype & _IO_XTYPE_MASK) != _IO_XTYPE_NONE) {
        return ENOSYS;
    }

    const char* buffer = current_payload();
    const std::size_t nbytes_total = current_payload_size();

    // Keep attr.nbytes in sync so nleft is computed the same way as the
    // official QNX 8.0 _IO_READ sample.
    ocb->attr->nbytes = static_cast<off_t>(nbytes_total);

    const std::size_t nleft =
        (ocb->offset < static_cast<off_t>(nbytes_total))
            ? (nbytes_total - static_cast<std::size_t>(ocb->offset))
            : 0;

    const std::size_t requested = static_cast<std::size_t>(_IO_READ_GET_NBYTES(msg));
    const std::size_t nbytes = (requested < nleft) ? requested : nleft;

    int nparts = 0;
    if (nbytes > 0) {
        SETIOV(ctp->iov, const_cast<char*>(buffer + ocb->offset), nbytes);
        _IO_SET_READ_NBYTES(ctp, nbytes);
        ocb->offset += static_cast<off_t>(nbytes);
        nparts = 1;
    } else {
        _IO_SET_READ_NBYTES(ctp, 0);
        nparts = 0;
    }

    if (msg->i.nbytes > 0) {
        ocb->attr->flags |= IOFUNC_ATTR_ATIME;
    }

    return _RESMGR_NPARTS(nparts);
}

int main(int argc, char** argv) {
    (void)argc;

    dispatch_t* dpp = dispatch_create();
    if (dpp == nullptr) {
        std::fprintf(stderr, "%s: dispatch_create() failed\n", argv[0]);
        return EXIT_FAILURE;
    }

    resmgr_attr_t rattr{};
    rattr.nparts_max = 1;
    rattr.msg_max_size = 2048;

    iofunc_func_init(_RESMGR_CONNECT_NFUNCS, &g_connect_funcs,
                     _RESMGR_IO_NFUNCS, &g_io_funcs);
    g_io_funcs.read = io_read;
    g_io_funcs.read64 = io_read;

    iofunc_attr_init(&g_attr, S_IFNAM | 0666, nullptr, nullptr);
    g_attr.nbytes = static_cast<off_t>(current_payload_size());

    const int id = resmgr_attach(dpp, &rattr, "/dev/starlink", _FTYPE_ANY, 0,
                                 &g_connect_funcs, &g_io_funcs, &g_attr);
    if (id == -1) {
        std::fprintf(stderr,
                     "%s: resmgr_attach(\"/dev/starlink\") failed: %s\n"
                     "    Run as root on the QNX 8.0 target.\n",
                     argv[0], std::strerror(errno));
        return EXIT_FAILURE;
    }

    dispatch_context_t* ctp = dispatch_context_alloc(dpp);
    if (ctp == nullptr) {
        std::fprintf(stderr, "%s: dispatch_context_alloc() failed\n", argv[0]);
        return EXIT_FAILURE;
    }

    std::printf("starlink_rm: mounted /dev/starlink (awaiting live dish)\n");
    std::fflush(stdout);

    for (;;) {
        ctp = dispatch_block(ctp);
        if (ctp == nullptr) {
            std::fprintf(stderr, "%s: dispatch_block() failed: %s\n", argv[0],
                         std::strerror(errno));
            return EXIT_FAILURE;
        }
        dispatch_handler(ctp);
    }
}

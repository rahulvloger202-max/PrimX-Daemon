#include <jni.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include <openssl/aead.h>
#include <openssl/bytestring.h>
#include <openssl/curve25519.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/hkdf.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

namespace {

constexpr uint8_t kHeaderVersion = 1;
constexpr uint8_t kTypeSpake2Msg = 0;
constexpr uint8_t kTypePeerInfo = 1;
constexpr size_t kHeaderSize = 6;
constexpr size_t kMaxPayloadSize = 16384;
constexpr size_t kPeerInfoSize = 8192;
constexpr size_t kExportKeySize = 64;
constexpr size_t kAesKeySize = 16;
constexpr size_t kNonceSize = 12;

// AOSP includes the NUL terminator in EKM label and SPAKE2 identities.
constexpr char kExportedKeyLabel[] = "adb-label";
constexpr uint8_t kClientName[] = "adb pair client";
constexpr uint8_t kServerName[] = "adb pair server";
constexpr uint8_t kHkdfInfo[] = "adb pairing_auth aes-128-gcm key";

std::string sslLastError(const char* fallback) {
    unsigned long code = ERR_get_error();
    if (code == 0) return std::string(fallback);
    char buf[256] = {};
    ERR_error_string_n(code, buf, sizeof(buf));
    return std::string(buf);
}

std::string jstringToStd(JNIEnv* env, jstring js) {
    if (!js) return "";
    const char* raw = env->GetStringUTFChars(js, nullptr);
    if (!raw) return "";
    std::string out(raw);
    env->ReleaseStringUTFChars(js, raw);
    return out;
}

std::vector<uint8_t> jbytesToVec(JNIEnv* env, jbyteArray arr) {
    if (!arr) return {};
    jsize len = env->GetArrayLength(arr);
    if (len <= 0) return {};
    std::vector<uint8_t> out(static_cast<size_t>(len));
    env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
    return out;
}

int connectTcpWithTimeout(const std::string& host, int port, int timeoutSec, std::string& errOut) {
    struct addrinfo hints = {};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;

    struct addrinfo* res = nullptr;
    std::string portStr = std::to_string(port);
    int gai = getaddrinfo(host.c_str(), portStr.c_str(), &hints, &res);
    if (gai != 0 || !res) {
        errOut = std::string("DNS_RESOLVE:") + gai_strerror(gai);
        return -1;
    }

    int sock = -1;
    int lastErrno = 0;
    for (struct addrinfo* p = res; p != nullptr; p = p->ai_next) {
        int fd = socket(p->ai_family, p->ai_socktype, p->ai_protocol);
        if (fd < 0) {
            lastErrno = errno;
            continue;
        }

        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0) fcntl(fd, F_SETFL, flags | O_NONBLOCK);

        int rc = connect(fd, p->ai_addr, p->ai_addrlen);
        if (rc < 0 && errno == EINPROGRESS) {
            fd_set wfds;
            FD_ZERO(&wfds);
            FD_SET(fd, &wfds);
            struct timeval tv = {};
            tv.tv_sec = timeoutSec;
            tv.tv_usec = 0;
            int sel = select(fd + 1, nullptr, &wfds, nullptr, &tv);
            if (sel > 0) {
                int soErr = 0;
                socklen_t slen = sizeof(soErr);
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &soErr, &slen) == 0 && soErr == 0) {
                    rc = 0;
                } else {
                    lastErrno = soErr != 0 ? soErr : ECONNREFUSED;
                }
            } else if (sel == 0) {
                lastErrno = ETIMEDOUT;
            } else {
                lastErrno = errno;
            }
        } else if (rc < 0) {
            lastErrno = errno;
        }

        if (rc == 0) {
            if (flags >= 0) fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);
            struct timeval ioTv = {};
            ioTv.tv_sec = 15;
            ioTv.tv_usec = 0;
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &ioTv, sizeof(ioTv));
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &ioTv, sizeof(ioTv));
            sock = fd;
            break;
        }
        close(fd);
    }

    freeaddrinfo(res);
    if (sock < 0) {
        errOut = std::string("TCP_CONNECT:") + strerror(lastErrno != 0 ? lastErrno : ECONNREFUSED);
    }
    return sock;
}

bool sslWriteExact(SSL* ssl, const uint8_t* data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        int n = SSL_write(ssl, data + sent, static_cast<int>(len - sent));
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool sslReadExact(SSL* ssl, uint8_t* out, size_t len) {
    size_t got = 0;
    while (got < len) {
        int n = SSL_read(ssl, out + got, static_cast<int>(len - got));
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

bool sendPacket(SSL* ssl, uint8_t type, const uint8_t* payload, size_t len) {
    if (len > kMaxPayloadSize) return false;
    uint8_t hdr[kHeaderSize];
    hdr[0] = kHeaderVersion;
    hdr[1] = type;
    hdr[2] = static_cast<uint8_t>((len >> 24) & 0xFF);
    hdr[3] = static_cast<uint8_t>((len >> 16) & 0xFF);
    hdr[4] = static_cast<uint8_t>((len >> 8) & 0xFF);
    hdr[5] = static_cast<uint8_t>(len & 0xFF);
    if (!sslWriteExact(ssl, hdr, kHeaderSize)) return false;
    return len == 0 || sslWriteExact(ssl, payload, len);
}

bool recvPacket(SSL* ssl, uint8_t expectedType, std::vector<uint8_t>& outPayload, std::string& errOut) {
    uint8_t hdr[kHeaderSize] = {};
    if (!sslReadExact(ssl, hdr, kHeaderSize)) {
        errOut = "RECV_HEADER_EOF:" + sslLastError("socket_closed");
        return false;
    }
    if (hdr[0] != kHeaderVersion) {
        errOut = "UNSUPPORTED_PACKET_VERSION:" + std::to_string(hdr[0]);
        return false;
    }
    if (hdr[1] != expectedType) {
        errOut = "UNEXPECTED_PACKET_TYPE:" + std::to_string(hdr[1]);
        return false;
    }
    uint32_t len = (static_cast<uint32_t>(hdr[2]) << 24)
            | (static_cast<uint32_t>(hdr[3]) << 16)
            | (static_cast<uint32_t>(hdr[4]) << 8)
            | static_cast<uint32_t>(hdr[5]);
    if (len == 0 || len > kMaxPayloadSize) {
        errOut = "INVALID_PAYLOAD_LEN:" + std::to_string(len);
        return false;
    }
    outPayload.resize(len);
    if (!sslReadExact(ssl, outPayload.data(), len)) {
        errOut = "RECV_PAYLOAD_EOF:" + sslLastError("truncated");
        return false;
    }
    return true;
}

EVP_PKEY* parsePrivateKeyDer(const std::vector<uint8_t>& der) {
    if (der.empty()) return nullptr;
    CBS cbs;
    CBS_init(&cbs, der.data(), der.size());
    EVP_PKEY* pkey = EVP_parse_private_key(&cbs);
    if (pkey) return pkey;
    const uint8_t* ptr = der.data();
    return d2i_AutoPrivateKey(nullptr, &ptr, static_cast<long>(der.size()));
}

std::string runPairing(const std::string& host,
                       int port,
                       const std::string& code,
                       const std::vector<uint8_t>& privDer,
                       const std::vector<uint8_t>& certDer,
                       const std::vector<uint8_t>& adbPubKey) {
    if (host.empty() || port <= 0 || port > 65535) return "ERR:INVALID_HOST_OR_PORT";
    if (code.empty()) return "ERR:EMPTY_PAIRING_CODE";
    if (privDer.empty() || certDer.empty()) return "ERR:MISSING_CLIENT_CERT_OR_KEY";
    if (adbPubKey.empty()) return "ERR:EMPTY_ADB_PUBKEY";

    ERR_clear_error();

    EVP_PKEY* pkey = parsePrivateKeyDer(privDer);
    if (!pkey) return "ERR:PARSE_PRIVKEY:" + sslLastError("invalid_pkcs8");

    const uint8_t* certPtr = certDer.data();
    X509* cert = d2i_X509(nullptr, &certPtr, static_cast<long>(certDer.size()));
    if (!cert) {
        EVP_PKEY_free(pkey);
        return "ERR:PARSE_CERT:" + sslLastError("invalid_x509");
    }

    SSL_CTX* ctx = SSL_CTX_new(TLS_client_method());
    if (!ctx) {
        X509_free(cert);
        EVP_PKEY_free(pkey);
        return "ERR:SSL_CTX_NEW";
    }

    int fd = -1;
    SSL* ssl = nullptr;
    SPAKE2_CTX* spake = nullptr;
    EVP_AEAD_CTX aead;
    bool aeadInit = false;
    std::string result;

    do {
        if (!SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION)
                || !SSL_CTX_set_max_proto_version(ctx, TLS1_3_VERSION)) {
            result = "ERR:TLS13_CONFIG:" + sslLastError("proto_version");
            break;
        }
        SSL_CTX_set_verify(ctx, SSL_VERIFY_NONE, nullptr);

        if (SSL_CTX_use_certificate(ctx, cert) != 1) {
            result = "ERR:USE_CERT:" + sslLastError("cert_rejected");
            break;
        }
        if (SSL_CTX_use_PrivateKey(ctx, pkey) != 1) {
            result = "ERR:USE_PRIVKEY:" + sslLastError("key_rejected");
            break;
        }

        std::string connErr;
        fd = connectTcpWithTimeout(host, port, 10, connErr);
        if (fd < 0) {
            result = "ERR:" + connErr;
            break;
        }

        ssl = SSL_new(ctx);
        if (!ssl || SSL_set_fd(ssl, fd) != 1) {
            result = "ERR:SSL_NEW:" + sslLastError("fd_attach");
            break;
        }

        if (SSL_connect(ssl) != 1) {
            result = "ERR:TLS_HANDSHAKE:" + sslLastError("connect_failed");
            break;
        }

        uint8_t ekm[kExportKeySize] = {};
        if (SSL_export_keying_material(ssl, ekm, sizeof(ekm),
                                       kExportedKeyLabel, sizeof(kExportedKeyLabel),
                                       nullptr, 0, 0) != 1) {
            result = "ERR:EKM_EXPORT:" + sslLastError("ekm_failed");
            break;
        }

        std::vector<uint8_t> pswdAndEkm;
        pswdAndEkm.reserve(code.size() + sizeof(ekm));
        pswdAndEkm.insert(pswdAndEkm.end(), code.begin(), code.end());
        pswdAndEkm.insert(pswdAndEkm.end(), ekm, ekm + sizeof(ekm));

        spake = SPAKE2_CTX_new(spake2_role_alice,
                               kClientName, sizeof(kClientName),
                               kServerName, sizeof(kServerName));
        if (!spake) {
            result = "ERR:SPAKE2_CTX_NEW";
            break;
        }

        uint8_t myMsg[SPAKE2_MAX_MSG_SIZE] = {};
        size_t myMsgLen = 0;
        if (SPAKE2_generate_msg(spake, myMsg, &myMsgLen, sizeof(myMsg),
                                pswdAndEkm.data(), pswdAndEkm.size()) != 1) {
            result = "ERR:SPAKE2_GEN_MSG";
            break;
        }

        if (!sendPacket(ssl, kTypeSpake2Msg, myMsg, myMsgLen)) {
            result = "ERR:SEND_SPAKE2:" + sslLastError("write_failed");
            break;
        }

        std::vector<uint8_t> theirMsg;
        std::string pktErr;
        if (!recvPacket(ssl, kTypeSpake2Msg, theirMsg, pktErr)) {
            result = "ERR:RECV_SPAKE2:" + pktErr;
            break;
        }

        uint8_t keyMaterial[SPAKE2_MAX_KEY_SIZE] = {};
        size_t keyMaterialLen = 0;
        if (SPAKE2_process_msg(spake, keyMaterial, &keyMaterialLen, sizeof(keyMaterial),
                               theirMsg.data(), theirMsg.size()) != 1) {
            result = "ERR:SPAKE2_VERIFY_FAILED";
            break;
        }

        uint8_t aesKey[kAesKeySize] = {};
        if (HKDF(aesKey, sizeof(aesKey), EVP_sha256(),
                 keyMaterial, keyMaterialLen,
                 nullptr, 0,
                 kHkdfInfo, sizeof(kHkdfInfo) - 1) != 1) {
            result = "ERR:HKDF_FAILED";
            break;
        }

        EVP_AEAD_CTX_zero(&aead);
        if (EVP_AEAD_CTX_init(&aead, EVP_aead_aes_128_gcm(), aesKey, sizeof(aesKey),
                              EVP_AEAD_DEFAULT_TAG_LENGTH, nullptr) != 1) {
            result = "ERR:AEAD_INIT_FAILED";
            break;
        }
        aeadInit = true;

        std::vector<uint8_t> myPeer(kPeerInfoSize, 0);
        myPeer[0] = 0;  // PeerInfo::ADB_RSA_PUB_KEY
        size_t copyLen = adbPubKey.size();
        if (copyLen > kPeerInfoSize - 2) copyLen = kPeerInfoSize - 2;
        std::memcpy(myPeer.data() + 1, adbPubKey.data(), copyLen);

        uint8_t encNonce[kNonceSize] = {};
        std::vector<uint8_t> sealed(kPeerInfoSize + EVP_AEAD_max_overhead(EVP_aead_aes_128_gcm()));
        size_t sealedLen = 0;
        if (EVP_AEAD_CTX_seal(&aead, sealed.data(), &sealedLen, sealed.size(),
                              encNonce, sizeof(encNonce),
                              myPeer.data(), myPeer.size(),
                              nullptr, 0) != 1) {
            result = "ERR:AEAD_SEAL_FAILED";
            break;
        }

        if (!sendPacket(ssl, kTypePeerInfo, sealed.data(), sealedLen)) {
            result = "ERR:SEND_PEER_INFO:" + sslLastError("write_failed");
            break;
        }

        std::vector<uint8_t> theirSealed;
        if (!recvPacket(ssl, kTypePeerInfo, theirSealed, pktErr)) {
            result = "ERR:RECV_PEER_INFO:" + pktErr;
            break;
        }

        uint8_t decNonce[kNonceSize] = {};
        std::vector<uint8_t> theirPeer(theirSealed.size());
        size_t theirPeerLen = 0;
        if (EVP_AEAD_CTX_open(&aead, theirPeer.data(), &theirPeerLen, theirPeer.size(),
                              decNonce, sizeof(decNonce),
                              theirSealed.data(), theirSealed.size(),
                              nullptr, 0) != 1) {
            result = "ERR:WRONG_PAIRING_CODE_OR_DECRYPT_FAILED";
            break;
        }

        std::string peerGuid;
        if (theirPeerLen > 1) {
            for (size_t i = 1; i < theirPeerLen; ++i) {
                uint8_t ch = theirPeer[i];
                if (ch == 0) break;
                if (ch >= 32 && ch < 127) peerGuid.push_back(static_cast<char>(ch));
            }
        }
        result = "OK:" + (peerGuid.empty() ? "paired" : peerGuid);
    } while (false);

    if (aeadInit) EVP_AEAD_CTX_cleanup(&aead);
    if (spake) SPAKE2_CTX_free(spake);
    if (ssl) {
        SSL_shutdown(ssl);
        SSL_free(ssl);
    }
    if (fd >= 0) close(fd);
    SSL_CTX_free(ctx);
    X509_free(cert);
    EVP_PKEY_free(pkey);
    return result;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_primx_daemon_core_PrimxAdbPairingNative_nativeVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF("primx_adb_pair_v1_boringssl");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_primx_daemon_core_PrimxAdbPairingNative_nativePair(
        JNIEnv* env,
        jclass,
        jstring jHost,
        jint port,
        jstring jCode,
        jbyteArray jPrivDer,
        jbyteArray jCertDer,
        jbyteArray jPubKey) {
    std::string host = jstringToStd(env, jHost);
    std::string code = jstringToStd(env, jCode);
    std::vector<uint8_t> privDer = jbytesToVec(env, jPrivDer);
    std::vector<uint8_t> certDer = jbytesToVec(env, jCertDer);
    std::vector<uint8_t> pubKey = jbytesToVec(env, jPubKey);

    std::string res = runPairing(host, static_cast<int>(port), code, privDer, certDer, pubKey);
    return env->NewStringUTF(res.c_str());
}
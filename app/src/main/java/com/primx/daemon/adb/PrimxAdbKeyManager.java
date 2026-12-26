package com.primx.daemon.adb;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Cipher;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

public final class PrimxAdbKeyManager {

    private static final String PREF_NAME = "primx_daemon_adb_keys";
    private static final String KEY_PRIV = "rsa_priv_pkcs8";
    private static final String KEY_PUB = "rsa_pub_x509";
    private static final String KEY_CERT = "x509_cert_der";
    private static final String KEY_ALIAS = "primx_adb";

    private static final int ADB_MODULUS_WORDS = 64;
    private static final int ADB_MODULUS_BYTES = 256;

    // DER AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL
    private static final byte[] ALG_SHA256_WITH_RSA = new byte[] {
            0x30, 0x0D,
            0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B,
            0x05, 0x00
    };

    // DER DigestInfo prefix for SHA-1 (used by Android 10 ADB AUTH_SIGNATURE)
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = new byte[] {
            0x30, 0x21,
            0x30, 0x09,
            0x06, 0x05, 0x2B, 0x0E, 0x03, 0x02, 0x1A,
            0x05, 0x00,
            0x04, 0x14
    };

    public static final class KeyBundle {
        public final PrivateKey privateKey;
        public final RSAPublicKey publicKey;
        public final X509Certificate certificate;

        KeyBundle(PrivateKey privateKey, RSAPublicKey publicKey, X509Certificate certificate) {
            this.privateKey = privateKey;
            this.publicKey = publicKey;
            this.certificate = certificate;
        }
    }

    private static volatile KeyBundle cachedBundle = null;

    private PrimxAdbKeyManager() {}

    public static synchronized KeyBundle getOrCreate(Context ctx) throws Exception {
        if (cachedBundle != null) {
            return cachedBundle;
        }
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String privB64 = sp.getString(KEY_PRIV, null);
        String pubB64 = sp.getString(KEY_PUB, null);
        String certB64 = sp.getString(KEY_CERT, null);

        if (privB64 != null && pubB64 != null && certB64 != null) {
            try {
                KeyFactory kf = KeyFactory.getInstance("RSA");
                PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB64, Base64.NO_WRAP)));
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                X509Certificate cert = (X509Certificate) cf.generateCertificate(
                        new ByteArrayInputStream(Base64.decode(certB64, Base64.NO_WRAP)));
                if (pub instanceof RSAPublicKey && cert != null) {
                    cachedBundle = new KeyBundle(priv, (RSAPublicKey) pub, cert);
                    return cachedBundle;
                }
            } catch (Throwable ignored) {
                // Corrupt stored keypair; regenerate fresh below
            }
        }

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        PrivateKey priv = kp.getPrivate();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        byte[] certDer = buildSelfSignedX509Der(priv, pub, "PrimX-Daemon");

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));

        sp.edit()
                .putString(KEY_PRIV, Base64.encodeToString(priv.getEncoded(), Base64.NO_WRAP))
                .putString(KEY_PUB, Base64.encodeToString(pub.getEncoded(), Base64.NO_WRAP))
                .putString(KEY_CERT, Base64.encodeToString(certDer, Base64.NO_WRAP))
                .apply();

        cachedBundle = new KeyBundle(priv, pub, cert);
        return cachedBundle;
    }

    public static synchronized void resetKeys(Context ctx) {
        cachedBundle = null;
        if (ctx != null) {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply();
        }
    }

    public static SSLContext createSslContext(Context ctx) throws Exception {
        final KeyBundle bundle = getOrCreate(ctx);
        X509KeyManager km = new X509KeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return new String[] { KEY_ALIAS };
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return KEY_ALIAS;
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return null;
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return null;
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[] { bundle.certificate };
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return bundle.privateKey;
            }
        };

        X509TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(new KeyManager[] { km }, new TrustManager[] { tm }, new SecureRandom());
        return ssl;
    }

    public static String getAdbPublicKeyString(Context ctx) throws Exception {
        KeyBundle bundle = getOrCreate(ctx);
        byte[] struct = encodeAndroidRsaPublicKey(bundle.publicKey);
        return Base64.encodeToString(struct, Base64.NO_WRAP) + " primx@daemon";
    }

    public static byte[] getAdbPublicKeyPayload(Context ctx) throws Exception {
        byte[] strBytes = getAdbPublicKeyString(ctx).getBytes("UTF-8");
        byte[] out = new byte[strBytes.length + 1];
        System.arraycopy(strBytes, 0, out, 0, strBytes.length);
        out[strBytes.length] = 0;
        return out;
    }

    public static byte[] signAdbAuthToken(Context ctx, byte[] token) throws Exception {
        KeyBundle bundle = getOrCreate(ctx);
        byte[] digestInfo = new byte[SHA1_DIGEST_INFO_PREFIX.length + token.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.length, token.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, bundle.privateKey);
        return cipher.doFinal(digestInfo);
    }

    public static String getShortFingerprint(Context ctx) {
        try {
            KeyBundle bundle = getOrCreate(ctx);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(bundle.certificate.getEncoded());
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 6 && i < dig.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format(Locale.US, "%02X", dig[i] & 0xFF));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "ERR";
        }
    }

    private static byte[] encodeAndroidRsaPublicKey(RSAPublicKey pub) {
        BigInteger n = pub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger r = BigInteger.ONE.shiftLeft(ADB_MODULUS_BYTES * 8);
        BigInteger rr = r.multiply(r).mod(n);
        int n0inv = r32.subtract(n.modInverse(r32)).intValue();
        int exp = pub.getPublicExponent().intValue();

        byte[] out = new byte[4 + 4 + ADB_MODULUS_BYTES + ADB_MODULUS_BYTES + 4];
        int pos = 0;
        pos = putIntLe(out, pos, ADB_MODULUS_WORDS);
        pos = putIntLe(out, pos, n0inv);

        BigInteger remN = n;
        for (int i = 0; i < ADB_MODULUS_WORDS; i++) {
            pos = putIntLe(out, pos, remN.and(BigInteger.valueOf(0xFFFFFFFFL)).intValue());
            remN = remN.shiftRight(32);
        }
        BigInteger remRR = rr;
        for (int i = 0; i < ADB_MODULUS_WORDS; i++) {
            pos = putIntLe(out, pos, remRR.and(BigInteger.valueOf(0xFFFFFFFFL)).intValue());
            remRR = remRR.shiftRight(32);
        }
        putIntLe(out, pos, exp);
        return out;
    }

    private static int putIntLe(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
        return off + 4;
    }

    private static byte[] buildSelfSignedX509Der(PrivateKey priv, RSAPublicKey pub, String commonName) throws Exception {
        byte[] version = derWrap(0xA0, derWrap(0x02, new byte[] { 0x02 })); // v3

        byte[] serialRaw = new byte[8];
        new SecureRandom().nextBytes(serialRaw);
        serialRaw[0] = (byte) ((serialRaw[0] & 0x7F) | 0x01);
        byte[] serial = derPositiveInteger(serialRaw);

        byte[] dn = buildCommonNameDn(commonName);

        long now = System.currentTimeMillis();
        long notBefore = now - 86400000L; // -1 day clock skew guard
        long notAfter = now + (20L * 365L * 86400000L);
        byte[] validity = derSequence(derConcat(derTime(notBefore), derTime(notAfter)));

        byte[] spki = pub.getEncoded();

        byte[] tbsContent = derConcat(version, serial, ALG_SHA256_WITH_RSA, dn, validity, dn, spki);
        byte[] tbsDer = derSequence(tbsContent);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(priv);
        signer.update(tbsDer);
        byte[] sigBytes = signer.sign();

        byte[] sigBitString = derBitString(sigBytes);
        return derSequence(derConcat(tbsDer, ALG_SHA256_WITH_RSA, sigBitString));
    }

    private static byte[] buildCommonNameDn(String cn) throws Exception {
        byte[] oidCn = new byte[] { 0x06, 0x03, 0x55, 0x04, 0x03 }; // 2.5.4.3
        byte[] utf8 = derWrap(0x0C, cn.getBytes("UTF-8"));
        byte[] atv = derSequence(derConcat(oidCn, utf8));
        byte[] rdn = derWrap(0x31, atv);
        return derSequence(rdn);
    }

    private static byte[] derTime(long epochMs) throws Exception {
        Date d = new Date(epochMs);
        SimpleDateFormat yearFmt = new SimpleDateFormat("yyyy", Locale.US);
        yearFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        int year = Integer.parseInt(yearFmt.format(d));
        if (year >= 1950 && year <= 2049) {
            SimpleDateFormat utc = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
            utc.setTimeZone(TimeZone.getTimeZone("UTC"));
            return derWrap(0x17, utc.format(d).getBytes("US-ASCII"));
        } else {
            SimpleDateFormat gen = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
            gen.setTimeZone(TimeZone.getTimeZone("UTC"));
            return derWrap(0x18, gen.format(d).getBytes("US-ASCII"));
        }
    }

    private static byte[] derPositiveInteger(byte[] raw) {
        int off = 0;
        while (off < raw.length - 1 && raw[off] == 0) {
            off++;
        }
        boolean needZero = (raw[off] & 0x80) != 0;
        int len = (raw.length - off) + (needZero ? 1 : 0);
        byte[] body = new byte[len];
        if (needZero) {
            body[0] = 0;
            System.arraycopy(raw, off, body, 1, raw.length - off);
        } else {
            System.arraycopy(raw, off, body, 0, raw.length - off);
        }
        return derWrap(0x02, body);
    }

    private static byte[] derBitString(byte[] bytes) {
        byte[] body = new byte[bytes.length + 1];
        body[0] = 0x00;
        System.arraycopy(bytes, 0, body, 1, bytes.length);
        return derWrap(0x03, body);
    }

    private static byte[] derSequence(byte[] body) {
        return derWrap(0x30, body);
    }

    private static byte[] derWrap(int tag, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 6);
        out.write(tag);
        int len = body.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else if (len < 65536) {
            out.write(0x82);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x83);
            out.write((len >>> 16) & 0xFF);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] derConcat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < parts.length; i++) {
            out.write(parts[i], 0, parts[i].length);
        }
        return out.toByteArray();
    }
}
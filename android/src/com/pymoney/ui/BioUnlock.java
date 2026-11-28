package com.pymoney.ui;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import com.pymoney.R;
import com.pymoney.core.KeyEnvelope;
import com.pymoney.db.AppDb;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.concurrent.Executor;

import java.security.spec.MGF1ParameterSpec;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * 指纹门禁的钥匙层：用 AndroidKeyStore 里的 RSA-OAEP 密钥对包住和口令同一把 DEK。
 * 公钥加密（开通时同步做，不需要按指纹）、私钥解密（每次进门必须按指纹放行）。
 *
 * 不再用 AES-GCM：HyperOS 上 keystore 的 GCM Cipher 经 BiometricPrompt 的 CryptoObject
 * 转一圈后状态被弄坏，doFinal 抛 IllegalBlockSizeException，换哪个 Cipher 对象都没用。
 * RSA 对 32 字节 DEK 是标准用法，没有块大小的坑；而且加密发生在开通的同步代码里，
 * 彻底避开厂商回传 Cipher 的那一环。
 */
public final class BioUnlock {

    public interface Result {
        void ok();

        void fail(String message);
    }

    private static final String ALIAS = "pymoney.bio.rsa.v1";
    /** 旧版 AES 钥的别名，重建时一起删掉，别在 keystore 里留垃圾 */
    private static final String OLD_ALIAS = "pymoney.bio.dek.v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "RSA/ECB/OAEPPadding";
    /** 显式写死 OAEP 参数，别让 ROM 的默认摘要和 keystore 里的对不上 */
    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);

    private BioUnlock() {
    }

    public static boolean supported(Context context) {
        if (Build.VERSION.SDK_INT < 28) {
            return false;
        }
        try {
            BiometricManager manager = (BiometricManager) context.getSystemService(
                    Context.BIOMETRIC_SERVICE);
            return manager != null && manager.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 库里有指纹包、keystore 里也有私钥，两边都在才算开通 */
    public static boolean enabled(Context context) {
        if (Build.VERSION.SDK_INT < 28 || !AppDb.get(context).crypto().hasBioUnlock()) {
            return false;
        }
        return privateKey() != null;
    }

    /**
     * 开通：调用前必须已经用口令验证过身份（内存里有 DEK）。
     * 公钥加密是同步的，不需要按指纹，也不会有「开通时解包失败」这一步。
     */
    public static void enroll(final Activity activity, final Result result) {
        byte[] current = AppDb.get(activity).crypto().currentKeyCopy();
        if (current == null) {
            result.fail(activity.getString(R.string.bio_need_pass));
            return;
        }
        if (!supported(activity)) {
            KeyEnvelope.wipe(current);
            result.fail(activity.getString(R.string.bio_unsupported));
            return;
        }
        try {
            KeyPair pair = createKey();
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, pair.getPublic(), OAEP);
            byte[] packed = cipher.doFinal(current);
            KeyEnvelope.wipe(current);
            boolean ok = AppDb.get(activity).crypto().installBioWrapped(packed);
            if (ok) {
                result.ok();
            } else {
                result.fail(activity.getString(R.string.bio_save_failed));
            }
        } catch (Exception e) {
            KeyEnvelope.wipe(current);
            result.fail(activity.getString(R.string.bio_prepare_failed, describe(e)));
        }
    }

    /** 进门：指纹放行私钥后解出 DEK，交给 CryptoState */
    public static void unlock(final Activity activity, final Result result) {
        if (!enabled(activity)) {
            result.fail(activity.getString(R.string.bio_not_enabled));
            return;
        }
        final byte[] packed = AppDb.get(activity).crypto().envelope().bioWrapped;
        if (packed == null || packed.length == 0) {
            result.fail(activity.getString(R.string.bio_not_enabled));
            return;
        }
        final Cipher cipher;
        try {
            cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, privateKey(), OAEP);
        } catch (Exception e) {
            result.fail(activity.getString(R.string.bio_unlock_prepare_failed, describe(e)));
            return;
        }
        BiometricPrompt.AuthenticationCallback callback =
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(
                            BiometricPrompt.AuthenticationResult authResult) {
                        try {
                            // 厂商回传的 Cipher 状态可能坏，优先用交进去、已被系统放行的那把
                            byte[] dek;
                            try {
                                dek = cipher.doFinal(packed);
                            } catch (Exception first) {
                                BiometricPrompt.CryptoObject object = authResult.getCryptoObject();
                                Cipher alt = object == null ? null : object.getCipher();
                                if (alt == null || alt == cipher) {
                                    throw first;
                                }
                                dek = alt.doFinal(packed);
                            }
                            // adopt 内部会抹掉 dek；解不开时 dek 为 null，同样什么都不留
                            if (AppDb.get(activity).crypto().adopt(dek)) {
                                result.ok();
                            } else {
                                result.fail(activity.getString(R.string.bio_unwrap_failed,
                                        "验签不过"));
                            }
                        } catch (Exception e) {
                            result.fail(activity.getString(R.string.bio_unwrap_failed,
                                    describe(e)));
                        }
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence message) {
                        result.fail(activity.getString(R.string.bio_auth_error,
                                code, String.valueOf(message)));
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        Ui.toast(activity, activity.getString(R.string.bio_retry));
                    }
                };
        try {
            BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                    .setTitle(activity.getString(R.string.bio_title))
                    .setSubtitle(activity.getString(R.string.bio_unlock_subtitle))
                    .setNegativeButton(activity.getString(R.string.cancel), executor(activity),
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    // 取消由 onAuthenticationError 统一收尾
                                }
                            })
                    .build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(cipher),
                    new CancellationSignal(), executor(activity), callback);
        } catch (Exception e) {
            result.fail(activity.getString(R.string.bio_start_failed, describe(e)));
        }
    }

    /** 关掉指纹解锁：清库里那层包，再删系统钥匙 */
    public static void disable(Context context) {
        AppDb.get(context).crypto().clearBioWrapped();
        removeKey();
    }

    /** 关闭加密时用：库里的信封已清，这里只删系统钥匙 */
    public static void forgetKey() {
        removeKey();
    }

    // ---------- 内部 ----------

    private static KeyPair createKey() throws Exception {
        KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
        store.load(null);
        store.deleteEntry(OLD_ALIAS);
        store.deleteEntry(ALIAS);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setBlockModes(KeyProperties.BLOCK_MODE_ECB)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationValidityDurationSeconds(-1)
                // 不再设 setInvalidatedByBiometricEnrollment：部分 ROM 上它会让刚生成的钥匙
                // 立刻处于失效态，导致 init(DECRYPT_MODE) 抛 InvalidKeyException
                .build();
        KeyPairGenerator generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE);
        // Android 的 KeyPairGenerator 用 initialize()，不是桌面 JDK 的 init()
        generator.initialize(spec);
        return generator.generateKeyPair();
    }

    private static PrivateKey privateKey() {
        try {
            KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
            store.load(null);
            return (PrivateKey) store.getKey(ALIAS, null);
        } catch (Exception e) {
            return null;
        }
    }

    private static void removeKey() {
        try {
            KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
            store.load(null);
            store.deleteEntry(ALIAS);
            store.deleteEntry(OLD_ALIAS);
        } catch (Exception ignored) {
            // 删不掉也已经在库里关掉了，下次开通会重建
        }
    }

    private static Executor executor(Activity activity) {
        return activity.getMainExecutor();
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : "：" + message);
    }
}

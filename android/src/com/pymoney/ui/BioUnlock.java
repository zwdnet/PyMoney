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

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.concurrent.Executor;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 指纹解锁：系统指纹只负责放行 AndroidKeyStore 里那把密钥，由它把和口令同一把 DEK
 * 包住存进 AppCrypto。指纹特征不离开系统，口令也不落盘——库里多出来的只是又一层
 * DEK 包装，和口令包、恢复码包平级。
 *
 * 用平台自带的 BiometricPrompt.Builder(Context)，普通 Activity 就能弹，不引 AndroidX；
 * API 28 以下不实例化任何 biometric 类型，入口直接隐藏。
 *
 * 钥匙设成「每次使用都要认证」：认证成功回调里拿到的 Cipher 是系统放行过的，
 * 只能用来解这一次；认证完再拿到 Cipher 原件也用不了，防止被 root 抓着复用。
 */
public final class BioUnlock {

    /** 成功或失败都只回一次；失败原因已经是给人看的话 */
    public interface Result {
        void ok();

        void fail(String message);
    }

    private static final String ALIAS = "pymoney.bio.dek.v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final byte[] WRAP_AAD = "pymoney.bio-wrap.v1".getBytes(StandardCharsets.UTF_8);
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private BioUnlock() {
    }

    /** API 28 以下没有平台 BiometricPrompt；没有录入指纹也没必要摆一个点不动的按钮 */
    public static boolean supported(Context context) {
        if (Build.VERSION.SDK_INT < 28) {
            return false;
        }
        try {
            BiometricManager manager = (BiometricManager) context.getSystemService(
                    Context.BIOMETRIC_SERVICE);
            return manager != null && manager.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Throwable t) {
            // 厂商定制机上这个类偶尔会抛，宁可藏起入口也不能把安全页带崩
            return false;
        }
    }

    /** 库里有指纹包、keystore 里也有那把钥，两边都在才算开通 */
    public static boolean enabled(Context context) {
        if (Build.VERSION.SDK_INT < 28 || !AppDb.get(context).crypto().hasBioUnlock()) {
            return false;
        }
        return key() != null;
    }

    /**
     * 开通：要在已解锁（内存里有 DEK）时调，先按一次指纹确认，通过后把 DEK 包进信封。
     * 先验证再落库：验证没过，库里一个字节都不改。
     */
    public static void enroll(final Activity activity, final Result result) {
        byte[] current = AppDb.get(activity).crypto().currentKeyCopy();
        if (current == null) {
            result.fail(activity.getString(R.string.bio_need_pass));
            return;
        }
        final byte[] dek = current;
        if (!supported(activity)) {
            KeyEnvelope.wipe(dek);
            result.fail(activity.getString(R.string.bio_unsupported));
            return;
        }
        try {
            SecretKey secret = createKey();
            byte[] iv = new byte[IV_LENGTH];
            new SecureRandom().nextBytes(iv);
            final Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secret, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(WRAP_AAD);
            BiometricPrompt.AuthenticationCallback callback =
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult authResult) {
                            try {
                                Cipher authorized = authResult.getCryptoObject().getCipher();
                                byte[] body = authorized.doFinal(dek);
                                byte[] packed = join(iv, body);
                                KeyEnvelope.wipe(dek);
                                boolean ok = AppDb.get(activity).crypto()
                                        .installBioWrapped(packed);
                                if (ok) {
                                    result.ok();
                                } else {
                                    result.fail(activity.getString(R.string.bio_failed));
                                }
                            } catch (Exception e) {
                                KeyEnvelope.wipe(dek);
                                result.fail(activity.getString(R.string.bio_failed));
                            }
                        }

                        @Override
                        public void onAuthenticationError(int code, CharSequence message) {
                            KeyEnvelope.wipe(dek);
                            result.fail(activity.getString(R.string.bio_failed));
                        }

                        @Override
                        public void onAuthenticationFailed() {
                            Ui.toast(activity, activity.getString(R.string.bio_retry));
                        }
                    };
            BiometricPrompt prompt = prompt(activity,
                    activity.getString(R.string.bio_enroll_subtitle), callback);
            prompt.authenticate(new BiometricPrompt.CryptoObject(cipher),
                    new CancellationSignal(), executor(activity), callback);
        } catch (Exception e) {
            KeyEnvelope.wipe(dek);
            result.fail(activity.getString(R.string.bio_failed));
        }
    }

    /** 解锁：认证成功后用系统放行的 Cipher 解出 DEK，交给 CryptoState */
    public static void unlock(final Activity activity, final Result result) {
        if (!enabled(activity)) {
            result.fail(activity.getString(R.string.bio_not_enabled));
            return;
        }
        byte[] packed = AppDb.get(activity).crypto().envelope().bioWrapped;
        if (packed == null || packed.length <= IV_LENGTH) {
            result.fail(activity.getString(R.string.bio_not_enabled));
            return;
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(packed, 0, iv, 0, IV_LENGTH);
            final Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(WRAP_AAD);
            BiometricPrompt.AuthenticationCallback callback =
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult authResult) {
                            try {
                                Cipher authorized = authResult.getCryptoObject().getCipher();
                                byte[] dek = authorized.doFinal(packed, IV_LENGTH,
                                        packed.length - IV_LENGTH);
                                // adopt 内部会抹掉 dek；解不开时 dek 为 null，同样什么都不留
                                if (AppDb.get(activity).crypto().adopt(dek)) {
                                    result.ok();
                                } else {
                                    result.fail(activity.getString(R.string.bio_failed));
                                }
                            } catch (Exception e) {
                                result.fail(activity.getString(R.string.bio_failed));
                            }
                        }

                        @Override
                        public void onAuthenticationError(int code, CharSequence message) {
                            result.fail(activity.getString(R.string.bio_failed));
                        }

                        @Override
                        public void onAuthenticationFailed() {
                            Ui.toast(activity, activity.getString(R.string.bio_retry));
                        }
                    };
            BiometricPrompt prompt = prompt(activity,
                    activity.getString(R.string.bio_unlock_subtitle), callback);
            prompt.authenticate(new BiometricPrompt.CryptoObject(cipher),
                    new CancellationSignal(), executor(activity), callback);
        } catch (Exception e) {
            result.fail(activity.getString(R.string.bio_failed));
        }
    }

    /** 关掉指纹解锁：清库里那层包，再删系统钥匙 */
    public static void disable(Context context) {
        AppDb.get(context).crypto().clearBioWrapped();
        removeKey();
    }

    /** 关闭加密时用：库里的信封已随 removeEnvelope 清掉，这里只删系统钥匙 */
    public static void forgetKey() {
        removeKey();
    }

    // ---------- 内部 ----------

    private static BiometricPrompt prompt(Activity activity, String subtitle,
                                          BiometricPrompt.AuthenticationCallback callback) {
        BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.bio_title))
                .setSubtitle(subtitle)
                .setNegativeButton(activity.getString(R.string.cancel), executor(activity),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                // 取消由 onAuthenticationError(NegativeButton) 统一收尾
                            }
                        });
        if (Build.VERSION.SDK_INT >= 30) {
            // 只认系统录入的强生物识别（指纹），不把锁屏密码也算成「指纹解锁」
            builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG);
        }
        return builder.build();
    }

    private static Executor executor(Activity activity) {
        // Context.getMainExecutor() 和 BiometricPrompt 同为 API 28
        return activity.getMainExecutor();
    }

    private static SecretKey createKey() throws Exception {
        KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
        store.load(null);
        store.deleteEntry(ALIAS);                // 重建，免得沿用上次失败的旧参数
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256);
        if (Build.VERSION.SDK_INT >= 30) {
            // 第二个参数 0 = 每次使用都要重新认证
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        } else {
            spec.setUserAuthenticationValidityDurationSeconds(-1);
        }
        // 系统里增删指纹时这把钥直接作废，避免删掉旧指纹后还能靠残留密钥解开
        spec.setInvalidatedByBiometricEnrollment(true);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE);
        generator.init(spec.build());
        return generator.generateKey();
    }

    private static SecretKey key() {
        try {
            KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
            store.load(null);
            return (SecretKey) store.getKey(ALIAS, null);
        } catch (Exception e) {
            return null;
        }
    }

    private static void removeKey() {
        try {
            KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
            store.load(null);
            store.deleteEntry(ALIAS);
        } catch (Exception ignored) {
            // 删不掉也已经在库里关掉了，下次开通会重建
        }
    }

    private static byte[] join(byte[] head, byte[] tail) {
        byte[] out = new byte[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }
}

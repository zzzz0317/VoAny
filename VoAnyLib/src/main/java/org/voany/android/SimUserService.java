package org.voany.android;

import android.app.AppOpsManager;
import android.app.AsyncNotedAppOp;
import android.app.SyncNotedAppOp;
import android.content.Context;
import android.content.AttributionSource;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Base64;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Runs in Shizuku's shell process; callers cannot select arbitrary Binder operations. */
public class SimUserService extends ISimBridge.Stub {
    private static final String TAG = "VoAnySim";
    private final Context shell;

    private static void disableAppOpsMessageCollector() {
        try {
            java.lang.reflect.Field field = AppOpsManager.class.getDeclaredField("sMessageCollector");
            field.setAccessible(true);
            field.set(null, new AppOpsManager.OnOpNotedCallback() {
                @Override public void onNoted(SyncNotedAppOp op) {}
                @Override public void onSelfNoted(SyncNotedAppOp op) {}
                @Override public void onAsyncNoted(AsyncNotedAppOp asyncOp) {}
            });
            Log.i(TAG, "Disabled AppOpsManager.sMessageCollector");
        } catch (Throwable t) {
            Log.w(TAG, "Unable to disable AppOpsManager.sMessageCollector", t);
        }
    }

    public SimUserService(Context context) throws Exception {
        disableAppOpsMessageCollector();
        // app_process UserServices do not run the application's telephony initializer.
        Class<?> initializer = Class.forName("android.telephony.TelephonyFrameworkInitializer");
        if (initializer.getMethod("getTelephonyServiceManager").invoke(null) == null) {
            Class<?> manager = Class.forName("android.os.TelephonyServiceManager");
            initializer.getMethod("setTelephonyServiceManager", manager)
                    .invoke(null, manager.getConstructor().newInstance());
        }
        int uid = Process.myUid();
        String opPkg = uid == Process.ROOT_UID ? "root" : "com.android.shell";
        shell = context.createPackageContext("com.android.shell", 0);
        // createPackageContext inherits the caller's op package and attribution.
        // Telephony verifies both against the calling UID (root=0, shell=2000), so replace both together.
        java.lang.reflect.Field opPackage = shell.getClass().getDeclaredField("mOpPackageName");
        opPackage.setAccessible(true); opPackage.set(shell, opPkg);
        java.lang.reflect.Field attribution = shell.getClass().getDeclaredField("mAttributionSource");
        attribution.setAccessible(true);
        attribution.set(shell, new AttributionSource.Builder(uid)
                .setPackageName(opPkg).build());
        Log.i(TAG, "SimUserService initialized: uid=" + uid + " opPkg=" + opPkg);
    }

    private SubscriptionInfo requireSubscription(int id) {
        for (SubscriptionInfo info : subscriptions()) {
            if (info.getSubscriptionId() == id) return info;
        }
        throw new IllegalArgumentException("Selected subscription is no longer active");
    }

    private TelephonyManager phoneFor(int id) {
        return shell.getSystemService(TelephonyManager.class).createForSubscriptionId(id);
    }

    private TelephonyManager phone(int id) {
        requireSubscription(id);
        return phoneFor(id);
    }

    private int simStateForSlot(int slot) {
        if (slot < 0) return TelephonyManager.SIM_STATE_UNKNOWN;
        return shell.getSystemService(TelephonyManager.class).getSimState(slot);
    }

    private List<SubscriptionInfo> subscriptions() {
        List<SubscriptionInfo> list = shell.getSystemService(SubscriptionManager.class)
                .getActiveSubscriptionInfoList();
        return list == null ? new ArrayList<>() : list;
    }

    @Override public List<Bundle> getSubscriptions() {
        long token = Binder.clearCallingIdentity();
        try {
            List<Bundle> result = new ArrayList<>();
            for (SubscriptionInfo info : subscriptions()) {
                Bundle b = new Bundle();
                b.putInt("id", info.getSubscriptionId());
                b.putInt("slot", info.getSimSlotIndex());
                b.putString("carrier", String.valueOf(info.getCarrierName()));
                b.putString("mcc", info.getMccString());
                b.putString("mnc", info.getMncString());
                result.add(b);
            }
            return result;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private final java.util.concurrent.ExecutorService stateExecutor=java.util.concurrent.Executors.newSingleThreadExecutor();
    private TelephonyManager watchedPhone;
    private volatile StateCallback stateCallback;
    private static Boolean invokeBoolean(Object target, String... names) {
        for (String name : names) {
            try {
                Object value = target.getClass().getMethod(name).invoke(target);
                if (value instanceof Boolean) return (Boolean) value;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }
    private static Bundle registration(ServiceState service) {
        Bundle result = new Bundle();
        boolean known = false, home = false, roaming = false;
        if (service == null) {
            Log.w(TAG, "registration: ServiceState is null");
        } else {
            try {
                List<?> infos = (List<?>) ServiceState.class.getMethod("getNetworkRegistrationInfoList").invoke(service);
                if (infos != null) {
                    for (Object info : infos) {
                        int transport = (int) info.getClass().getMethod("getTransportType").invoke(info);
                        if (transport != 1) continue;
                        try {
                            int state = (int) info.getClass().getMethod("getRegistrationState").invoke(info);
                            known = true;
                            home |= state == 1;
                            roaming |= state == 5;
                        } catch (ReflectiveOperationException stateErr) {
                            Boolean reg = invokeBoolean(info, "isNetworkRegistered", "isRegistered");
                            Boolean roam = invokeBoolean(info, "isNetworkRoaming", "isRoaming");
                            if (reg != null) {
                                known = true;
                                boolean isRoam = reg && Boolean.TRUE.equals(roam);
                                roaming |= isRoam;
                                home |= reg && !isRoam;
                            } else {
                                Log.w(TAG, "registration: unable to read WWAN state", stateErr);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "registration: failed to inspect ServiceState", e);
                known = false;
            }
            if (!known) {
                Log.w(TAG, "registration: no WWAN NetworkRegistrationInfo found in " + service);
            }
        }
        result.putString("registration", !known ? "UNKNOWN" : roaming ? "ROAMING" : home ? "HOME" : "NOT_REGISTERED");
        result.putBoolean("isolated", known && !home && !roaming);
        return result;
    }
    @Override public Bundle getRegistration(int id) {
        long token = Binder.clearCallingIdentity();
        try {
            SubscriptionInfo info = requireSubscription(id);
            TelephonyManager tm = phoneFor(id);
            Bundle b = registration(tm.getServiceState());
            b.putBoolean("ready", simStateForSlot(info.getSimSlotIndex()) == TelephonyManager.SIM_STATE_READY);
            return b;
        } catch (RuntimeException e) {
            Log.e(TAG, "getRegistration(" + id + ") failed", e);
            throw e;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
    private final class StateCallback extends android.telephony.TelephonyCallback implements android.telephony.TelephonyCallback.ServiceStateListener {
        final int id;final ISimStateListener sink;
        StateCallback(int id,ISimStateListener sink){this.id=id;this.sink=sink;}
        @Override public void onServiceStateChanged(ServiceState service) {
            if (stateCallback != this) return;
            long token = Binder.clearCallingIdentity();
            try {
                Bundle b = registration(service);
                SubscriptionInfo info = requireSubscription(id);
                boolean ready = simStateForSlot(info.getSimSlotIndex()) == TelephonyManager.SIM_STATE_READY;
                sink.onRegistrationChanged(id, b.getString("registration"), ready, b.getBoolean("isolated"));
            } catch (Exception e) {
                Log.w(TAG, "onServiceStateChanged(" + id + ") dispatch failed", e);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
    }
    @Override public synchronized void watchRegistration(int id, ISimStateListener listener) {
        long token = Binder.clearCallingIdentity();
        try {
            if (watchedPhone != null && stateCallback != null) {
                try {
                    watchedPhone.unregisterTelephonyCallback(stateCallback);
                } catch (Exception e) {
                    Log.w(TAG, "unregisterTelephonyCallback failed", e);
                }
            }
            stateCallback = null;
            watchedPhone = null;
            if (listener == null) return;
            requireSubscription(id);
            TelephonyManager nextPhone = phoneFor(id);
            StateCallback nextCallback = new StateCallback(id, listener);
            watchedPhone = nextPhone;
            stateCallback = nextCallback;
            try {
                nextPhone.registerTelephonyCallback(stateExecutor, nextCallback);
            } catch (RuntimeException e) {
                watchedPhone = null;
                stateCallback = null;
                Log.e(TAG, "watchRegistration(" + id + ") failed", e);
                throw e;
            }
            nextCallback.onServiceStateChanged(nextPhone.getServiceState());
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private final java.util.Map<Integer, String> psiSmscCache = new java.util.concurrent.ConcurrentHashMap<>();

    @Override public Bundle getSim(int id) {
        long token = Binder.clearCallingIdentity();
        try {
            SubscriptionInfo info = requireSubscription(id);
            TelephonyManager tm = phoneFor(id);
            Bundle b = new Bundle();
            int slot = info.getSimSlotIndex();
            int state = simStateForSlot(slot);
        b.putInt("slot",slot);
        b.putBoolean("ready", state == TelephonyManager.SIM_STATE_READY);
        b.putInt("simState", state);
        Bundle registration=registration(tm.getServiceState());
        b.putAll(registration);
        String operator = tm.getSimOperator();
        if (operator != null && operator.matches("[0-9]{5,6}")) {
            b.putString("mcc", operator.substring(0, 3));
            String realm = "epc.mnc" + String.format(java.util.Locale.ROOT, "%03d",
                    Integer.parseInt(operator.substring(3))) + ".mcc" + operator.substring(0, 3)
                    + ".3gppnetwork.org";
            b.putString("epdg", "epdg." + realm.replace(".3gppnetwork.org", ".pub.3gppnetwork.org"));
            String imsi = readSubscriberId(tm, id);
            if (imsi != null && imsi.matches("[0-9]{5,15}")) {
                b.putString("nai", "0" + imsi + "@nai." + realm);
                String domain = realm.replace("epc.", "ims.");
                b.putString("imsDomain", domain);
                b.putString("impi", imsi + "@" + domain);
                b.putString("impu", "sip:" + imsi + "@" + domain);
                b.putString("imsIdentitySource", "IMSI");
            }
        }
        try {
            String impi = (String)TelephonyManager.class.getMethod("getIsimImpi").invoke(tm);
            String domain = (String)TelephonyManager.class.getMethod("getIsimDomain").invoke(tm);
            String[] impus = (String[])TelephonyManager.class.getMethod("getIsimImpu").invoke(tm);
            if (impi != null && !impi.isEmpty() && domain != null && !domain.isEmpty()
                    && impus != null && impus.length > 0 && impus[0] != null && !impus[0].isEmpty()) {
                b.putString("impi", impi); b.putString("impu", impus[0]); b.putString("imsDomain", domain);
                b.putString("imsIdentitySource", "ISIM");
            }
        } catch (ReflectiveOperationException ignored) { }
        try {
            String smsc=shell.getSystemService(android.telephony.SmsManager.class).createForSubscriptionId(id).getSmscAddress();
            if(smsc!=null){smsc=smsc.trim();if(smsc.matches("\\+?[0-9]{1,20}"))b.putString("smsc",smsc);}
        } catch (RuntimeException ignored) { }
        String psiSmsc = psiSmscCache.computeIfAbsent(id, k -> {
            String found = readPsiSmsc(tm);
            return found == null ? "" : found;
        });
            if (!psiSmsc.isEmpty()) {
                b.putString("psiSmsc", psiSmsc);
            }
            return b;
        } catch (RuntimeException e) {
            Log.e(TAG, "getSim(" + id + ") failed", e);
            throw e;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static String readSubscriberId(TelephonyManager tm, int id) {
        try {
            String imsi = tm.getSubscriberId();
            if (imsi != null && imsi.matches("[0-9]{5,15}")) return imsi;
        } catch (SecurityException e) {
            Log.w(TAG, "getSubscriberId denied, trying fallbacks: " + e.getMessage());
        }
        String viaSubInfo = readSubscriberIdViaPhoneSubInfo(id);
        if (viaSubInfo != null) return viaSubInfo;
        return readEfImsi(tm);
    }

    private static String readSubscriberIdViaPhoneSubInfo(int id) {
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "iphonesubinfo");
            if (binder == null) return null;
            Object subInfo = Class.forName("com.android.internal.telephony.IPhoneSubInfo$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (subInfo == null) return null;
            Object result;
            try {
                Method m = subInfo.getClass().getMethod("getSubscriberIdForSubscriber",
                        int.class, String.class, String.class);
                result = m.invoke(subInfo, id, null, null);
            } catch (NoSuchMethodException e) {
                Method m = subInfo.getClass().getMethod("getSubscriberIdForSubscriber",
                        int.class, String.class);
                result = m.invoke(subInfo, id, null);
            }
            if (result instanceof String) {
                String imsi = (String) result;
                if (imsi.matches("[0-9]{5,15}")) {
                    Log.i(TAG, "IMSI read via IPhoneSubInfo(null) len=" + imsi.length());
                    return imsi;
                }
            }
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Log.w(TAG, "IPhoneSubInfo null-package fallback failed: "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
        return null;
    }

    /** 3GPP TS 31.102 Section 4.2.2 EF_IMSI (0x6F07) fallback reader (no callingPackage check). */
    private static String readEfImsi(TelephonyManager tm) {
        String[] paths = new String[]{"3F007FFF", "3F007F20"};
        try {
            Method io = TelephonyManager.class.getMethod("iccExchangeSimIO",
                    int.class, int.class, int.class, int.class, int.class, String.class);
            for (String path : paths) {
                try {
                    byte[] resp = (byte[]) io.invoke(tm, 0x6F07, 0xB0, 0, 0, 9, path);
                    if (resp != null && resp.length == 2 && (resp[0] & 0xFF) == 0x6C) {
                        resp = (byte[]) io.invoke(tm, 0x6F07, 0xB0, 0, 0, resp[1] & 0xFF, path);
                    }
                    String imsi = parseEfImsi(resp);
                    if (imsi != null) {
                        Log.i(TAG, "EF_IMSI (" + path + ") ok len=" + imsi.length());
                        return imsi;
                    }
                    String sw = (resp != null && resp.length >= 2)
                            ? String.format(java.util.Locale.ROOT, "%02X%02X",
                                    resp[resp.length - 2] & 0xFF, resp[resp.length - 1] & 0xFF)
                            : "none";
                    Log.i(TAG, "EF_IMSI (" + path + ") empty/invalid len="
                            + (resp == null ? -1 : resp.length) + " sw=" + sw);
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    Log.i(TAG, "EF_IMSI (" + path + ") err=" + cause.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            Log.i(TAG, "EF_IMSI unavailable: " + e.getClass().getSimpleName());
        }
        return null;
    }

    /** Parse 3GPP TS 31.102 Section 4.2.2 EF_IMSI (0x6F07) binary contents. */
    public static String parseEfImsi(byte[] data) {
        if (data == null || data.length < 3) return null;
        int len = data[0] & 0xFF;
        if (len < 1 || len > 8) return null;
        int end = data.length;
        if (end == 1 + len + 2
                && (data[end - 2] & 0xFF) == 0x90
                && (data[end - 1] & 0xFF) == 0x00) {
            end -= 2;
        }
        if (1 + len > end) return null;
        int b1 = data[1] & 0xFF;
        if ((b1 & 0x07) != 0x01) return null;
        boolean odd = (b1 & 0x08) != 0;
        StringBuilder sb = new StringBuilder(15);
        int first = (b1 >>> 4) & 0x0F;
        if (first > 9) return null;
        sb.append((char) ('0' + first));
        for (int i = 2; i <= len; i++) {
            int b = data[i] & 0xFF;
            int lo = b & 0x0F;
            if (lo == 0x0F) break;
            if (lo > 9) return null;
            sb.append((char) ('0' + lo));
            int hi = (b >>> 4) & 0x0F;
            if (i == len && !odd) {
                if (hi != 0x0F) return null;
            } else {
                if (hi == 0x0F) break;
                if (hi > 9) return null;
                sb.append((char) ('0' + hi));
            }
        }
        String imsi = sb.toString();
        return imsi.matches("[0-9]{5,15}") ? imsi : null;
    }

    /** 3GPP TS 31.102 Section 4.2.91 / TS 31.103 Section 4.2.15 EF_PSISMSC (0x6FE5) reader. */
    private static String readPsiSmsc(TelephonyManager tm) {
        String[] paths = new String[]{"3F007F10", "3F007FFF"};
        try {
            Method io = TelephonyManager.class.getMethod("iccExchangeSimIO",
                    int.class, int.class, int.class, int.class, int.class, String.class);
            for (String path : paths) {
                try {
                    byte[] resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, 0, path);
                    if (resp != null && resp.length == 2 && (resp[0] & 0xFF) == 0x6C) {
                        resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, resp[1] & 0xFF, path);
                    }
                    String uri = parsePsiSmscTlv(resp);
                    if (uri == null) {
                        byte[] fcp = (byte[]) io.invoke(tm, 0x6FE5, 0xC0, 0, 0, 15, path);
                        int recLen = parseFcpRecordLength(fcp);
                        if (recLen > 0) {
                            resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, recLen, path);
                            uri = parsePsiSmscTlv(resp);
                        }
                    }
                    if (uri != null) {
                        android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") scheme="
                                + uri.split(":", 2)[0] + " len=" + uri.length());
                        return uri;
                    }
                    String sw = (resp != null && resp.length >= 2)
                            ? String.format(java.util.Locale.ROOT, "%02X%02X",
                                    resp[resp.length - 2] & 0xFF, resp[resp.length - 1] & 0xFF)
                            : "none";
                    android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") empty/absent len="
                            + (resp == null ? -1 : resp.length) + " sw=" + sw);
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") err=" + cause.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            android.util.Log.i("VoAnySim", "EF_PSISMSC unavailable: " + e.getClass().getSimpleName());
        }
        return null;
    }

    /** Extract linear-fixed record length from UICC FCP TLV (0x62 -> 0x82) or 2G SIM GET RESPONSE. */
    public static int parseFcpRecordLength(byte[] fcp) {
        if (fcp == null || fcp.length < 4) return -1;
        int end = fcp.length;
        if (end >= 2 && (fcp[end - 2] & 0xFF) == 0x90 && (fcp[end - 1] & 0xFF) == 0x00) end -= 2;
        if (end < 4) return -1;
        if ((fcp[0] & 0xFF) == 0x62) {
            int i = 2;
            if ((fcp[1] & 0xFF) == 0x81) i = 3;
            while (i + 2 <= end) {
                int tag = fcp[i++] & 0xFF;
                int len = fcp[i++] & 0xFF;
                if (i + len > end) break;
                if (tag == 0x82 && len >= 5) {
                    int recLen = ((fcp[i + 2] & 0xFF) << 8) | (fcp[i + 3] & 0xFF);
                    return recLen > 0 && recLen <= 255 ? recLen : -1;
                }
                i += len;
            }
            return -1;
        }
        if (end >= 15) {
            int recLen = fcp[14] & 0xFF;
            return recLen > 0 ? recLen : -1;
        }
        return -1;
    }

    /** Parse 3GPP TS 31.102 EF_PSISMSC TLV record (tag 0x80) with optional trailing SW1/SW2. */
    public static String parsePsiSmscTlv(byte[] record) {
        if (record == null || record.length < 4) return null;
        int end = record.length;
        // Strip trailing ISO 7816 status bytes (0x90 0x00) if present
        if (end >= 2 && (record[end - 2] & 0xFF) == 0x90 && (record[end - 1] & 0xFF) == 0x00) {
            end -= 2;
        }
        if (end < 3 || (record[0] & 0xFF) != 0x80) return null;
        int offset = 1;
        int len = record[offset++] & 0xFF;
        if (len == 0x81) {
            if (offset >= end) return null;
            len = record[offset++] & 0xFF;
        }
        if (len <= 0 || offset + len > end) return null;
        String uri = new String(record, offset, len, java.nio.charset.StandardCharsets.UTF_8).trim();
        return uri.matches("(?:sips?|tel):[^\\s<>\"\\\\]+") ? uri : null;
    }

    @Override public byte[] authenticate(int id, byte[] rand, byte[] autn) {
        long token = Binder.clearCallingIdentity();
        try {
            return authenticateApplication(id, rand, autn, TelephonyManager.APPTYPE_USIM);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override public byte[] authenticateIms(int id, byte[] rand, byte[] autn) {
        long token = Binder.clearCallingIdentity();
        try {
            boolean isim = "ISIM".equals(getSim(id).getString("imsIdentitySource"));
            return authenticateApplication(id, rand, autn, isim ? TelephonyManager.APPTYPE_ISIM : TelephonyManager.APPTYPE_USIM);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private byte[] authenticateApplication(int id, byte[] rand, byte[] autn, int appType) {
        if (rand == null || autn == null || rand.length != 16 || autn.length != 16)
            throw new IllegalArgumentException("RAND and AUTN must each contain 16 bytes");
        byte[] challenge = new byte[34];
        challenge[0] = 16; challenge[17] = 16;
        System.arraycopy(rand, 0, challenge, 1, 16);
        System.arraycopy(autn, 0, challenge, 18, 16);
        try {
            String response = phone(id).getIccAuthentication(appType,
                    TelephonyManager.AUTHTYPE_EAP_AKA, Base64.encodeToString(challenge, Base64.NO_WRAP));
            if (response == null) throw new IllegalStateException("USIM returned no AKA response");
            byte[] decoded = Base64.decode(response, Base64.DEFAULT);
            try {
                if (AkaCodec.validate(decoded) == 0xdb) {
                    int length = 36 + (decoded[1] & 255);
                    if (decoded.length != length) {
                        byte[] canonical = Arrays.copyOf(decoded, length);
                        Arrays.fill(decoded, (byte) 0);
                        return canonical;
                    }
                }
                return decoded;
            }
            catch (RuntimeException e) {
                android.util.Log.w("VoAnySim", "AKA response structure: bytes=" + decoded.length
                        + ", tag=" + (decoded.length > 0 ? decoded[0] & 255 : -1)
                        + ", firstLength=" + (decoded.length > 1 ? decoded[1] & 255 : -1));
                Arrays.fill(decoded, (byte) 0); throw e;
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "authenticate(" + id + ", appType=" + appType + ") failed", e);
            throw e;
        } finally {
            Arrays.fill(challenge, (byte) 0);
            Arrays.fill(rand, (byte) 0);
            Arrays.fill(autn, (byte) 0);
        }
    }

    @Override public void destroy() { System.exit(0); }
}

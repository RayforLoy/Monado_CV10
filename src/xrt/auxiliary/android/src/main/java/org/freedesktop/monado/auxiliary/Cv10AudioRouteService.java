// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Process;
import android.util.Log;
import androidx.annotation.Keep;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One-shot access to AudioService's media/game output preferences. */
@Keep
public final class Cv10AudioRouteService extends ICv10AudioRoute.Stub {
    private static final String TAG = "Cv10AudioRoute";
    private final int runtimeUid;
    private final AudioManager audio;

    @Keep public Cv10AudioRouteService(Context context) {
        runtimeUid = context.getApplicationInfo().uid;
        audio = context.getSystemService(AudioManager.class);
    }

    private long shellIdentity() {
        if (Process.myUid() != Process.SHELL_UID || Binder.getCallingUid() != runtimeUid) {
            throw new SecurityException("CV10 audio routing requires the Monado caller and Shizuku shell");
        }
        return Binder.clearCallingIdentity();
    }

    @Override public String planUsbHeadset(int headsetDeviceId) {
        long identity = shellIdentity();
        try {
            Device target = null;
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (device.getId() == headsetDeviceId && Cv10AudioRouting.isGlassOutput(device)) {
                    target = new Device(device.getType(), device.getAddress());
                    break;
                }
            }
            if (target == null) return null;
            Policy policy = new Policy();
            Map<Integer, Object> strategies = policy.mediaStrategies();
            if (strategies.isEmpty()) return null;
            JSONArray changes = new JSONArray();
            for (Map.Entry<Integer, Object> strategy : strategies.entrySet()) {
                List<Device> preferred = policy.preferred(strategy.getValue());
                boolean excluded = policy.excluded(strategy.getValue(), target);
                if (preferred.equals(List.of(target)) && !excluded) continue;
                JSONArray previous = new JSONArray();
                for (Device device : preferred) previous.put(device.toJson());
                changes.put(new JSONObject().put("id", strategy.getKey()).put("preferred", previous)
                        .put("excluded", excluded));
            }
            if (changes.length() == 0) return "";
            return new JSONObject().put("headset", true).put("target", target.toJson())
                    .put("changes", changes).toString();
        } catch (ReflectiveOperationException | JSONException | RuntimeException e) {
            Log.w(TAG, "Android media routing is unavailable", e);
            return null;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public boolean apply(String journal) { return update(journal, false); }
    @Override public boolean restore(String journal) { return update(journal, true); }

    private boolean update(String journal, boolean restoring) {
        long identity = shellIdentity();
        try {
            JSONObject plan = new JSONObject(journal);
            Device target = Device.fromJson(plan.getJSONObject("target"));
            Policy policy = new Policy();
            boolean headset = plan.getBoolean("headset");
            if (!restoring && !headset) return false;
            JSONArray changes = plan.getJSONArray("changes");
            boolean succeeded = true;
            for (int i = 0; i < changes.length(); i++) {
                JSONObject entry = changes.getJSONObject(i);
                Object strategy = policy.strategy(entry.getInt("id"));
                if (strategy == null) continue; // A strategy that no longer exists has no route to restore.
                List<Device> previous = new ArrayList<>();
                JSONArray saved = entry.getJSONArray("preferred");
                for (int j = 0; j < saved.length(); j++) previous.add(Device.fromJson(saved.getJSONObject(j)));
                boolean excluded = entry.getBoolean("excluded");
                if (restoring) {
                    succeeded &= restoreStrategy(policy, strategy, target, headset, previous, excluded);
                    continue;
                }
                if (!policy.preferred(strategy).equals(previous) || policy.excluded(strategy, target) != excluded)
                    return false;
                if (!policy.writePreferred(strategy, List.of(target))) return false;
                if (!policy.preferred(strategy).equals(List.of(target)) || policy.excluded(strategy, target)) return false;
            }
            return succeeded;
        } catch (ReflectiveOperationException | JSONException | RuntimeException e) {
            Log.w(TAG, restoring ? "Audio restore pending" : "Android rejected the media output preference", e);
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean restoreStrategy(Policy policy, Object strategy, Device target, boolean headset,
            List<Device> previous, boolean excluded) throws ReflectiveOperationException {
        List<Device> current = policy.preferred(strategy);
        boolean currentExcluded = policy.excluded(strategy, target);
        if (headset) {
            // Keep any choice Samsung's output picker or another client made after us.
            if (!current.equals(List.of(target)) || currentExcluded) return true;
            if (!current.equals(previous) && !policy.writePreferred(strategy, previous)) return false;
            if (!excluded || policy.writeExcluded(strategy, target, true)) return true;
            // Leave an actionable journal when restoring the old exclusion fails.
            if (policy.preferred(strategy).equals(previous)) policy.writePreferred(strategy, List.of(target));
            return false;
        }
        // A pre-update System Default journal may have put the CV10 USB output on this list.
        if (!currentExcluded) return true;
        List<Device> expected = new ArrayList<>(previous);
        expected.remove(target); // Android removes a non-default device from its preferred list.
        if (!policy.writeExcluded(strategy, target, false)) return false;
        if (current.equals(expected) && !previous.equals(expected)
                && !policy.writePreferred(strategy, previous)) {
            // Keep the journal actionable if Android accepted only the first part of the restore.
            policy.writeExcluded(strategy, target, true);
            return false;
        }
        return true;
    }

    private record Device(int type, String address) {
        JSONObject toJson() throws JSONException {
            return new JSONObject().put("type", type).put("address", address);
        }

        static Device fromJson(JSONObject value) throws JSONException {
            return new Device(value.getInt("type"), value.getString("address"));
        }
    }

    /** These AudioManager system APIs are available to the shell, outside the public SDK. */
    private final class Policy {
        private final Class<?> strategyType = Class.forName("android.media.audiopolicy.AudioProductStrategy");
        private final Class<?> deviceType = Class.forName("android.media.AudioDeviceAttributes");

        Policy() throws ClassNotFoundException {}

        Object strategy(int id) throws ReflectiveOperationException {
            return strategyType.getMethod("getAudioProductStrategyWithId", int.class).invoke(null, id);
        }

        Map<Integer, Object> mediaStrategies() throws ReflectiveOperationException {
            List<?> available = (List<?>) strategyType.getMethod("getAudioProductStrategies").invoke(null);
            Map<Integer, Object> result = new LinkedHashMap<>();
            for (int usage : new int[] {AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME}) {
                AudioAttributes attributes = new AudioAttributes.Builder().setUsage(usage).build();
                for (Object strategy : available) {
                    if (!(boolean) strategyType.getMethod("supportsAudioAttributes", AudioAttributes.class)
                            .invoke(strategy, attributes)) continue;
                    int id = (int) strategyType.getMethod("getId").invoke(strategy);
                    result.put(id, strategy);
                    break;
                }
            }
            return result;
        }

        List<Device> readDevices(String method, Object strategy) throws ReflectiveOperationException {
            List<Device> devices = new ArrayList<>();
            for (Object attributes : (List<?>) AudioManager.class.getMethod(method, strategyType).invoke(audio, strategy)) {
                devices.add(new Device((int) deviceType.getMethod("getType").invoke(attributes),
                        (String) deviceType.getMethod("getAddress").invoke(attributes)));
            }
            return devices;
        }

        List<Device> preferred(Object strategy) throws ReflectiveOperationException {
            return readDevices("getPreferredDevicesForStrategy", strategy);
        }

        boolean excluded(Object strategy, Device target) throws ReflectiveOperationException {
            return readDevices("getNonDefaultDevicesForStrategy", strategy).contains(target);
        }

        Object attributes(Device device) throws ReflectiveOperationException {
            int output = deviceType.getField("ROLE_OUTPUT").getInt(null);
            return deviceType.getConstructor(int.class, int.class, String.class)
                    .newInstance(output, device.type(), device.address());
        }

        boolean writePreferred(Object strategy, List<Device> devices) throws ReflectiveOperationException {
            if (devices.isEmpty()) {
                return (boolean) AudioManager.class.getMethod("removePreferredDeviceForStrategy", strategyType)
                        .invoke(audio, strategy);
            }
            List<Object> attributes = new ArrayList<>();
            for (Device device : devices) attributes.add(attributes(device));
            return (boolean) AudioManager.class.getMethod("setPreferredDevicesForStrategy", strategyType, List.class)
                    .invoke(audio, strategy, attributes);
        }

        boolean writeExcluded(Object strategy, Device device, boolean exclude) throws ReflectiveOperationException {
            String method = exclude ? "setDeviceAsNonDefaultForStrategy" : "removeDeviceAsNonDefaultForStrategy";
            return (boolean) AudioManager.class.getMethod(method, strategyType, deviceType)
                    .invoke(audio, strategy, attributes(device));
        }
    }

    @Override public void destroy() {
        if (Process.myUid() == Process.SHELL_UID) System.exit(0);
    }
}

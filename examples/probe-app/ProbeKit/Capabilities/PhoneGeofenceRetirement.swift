// SPDX-License-Identifier: MIT

import CoreLocation
import Foundation

/// Removes circular regions registered by app versions that exposed `location.geofence`.
public enum PhoneGeofenceRetirement {
    private static let completedKey = "phone-dsh.location-geofence-retired.v1"
    private static let queue = DispatchQueue(label: "dev.phone-dsh.geofence-retirement", qos: .utility)
    private static let lock = NSLock()
    private static var scheduled = false

    /// Defers geofence retirement off the main thread so `CLLocationManager`'s
    /// synchronous XPC calls to `locationd` never block app startup or FrontBoard
    /// on a fresh install.
    public static func scheduleIfNeeded(delaySeconds: TimeInterval = 1.0) {
        guard !UserDefaults.standard.bool(forKey: completedKey) else { return }
        lock.lock()
        let shouldEnqueue = !scheduled
        if shouldEnqueue { scheduled = true }
        lock.unlock()
        guard shouldEnqueue else { return }

        queue.asyncAfter(deadline: .now() + max(0, delaySeconds)) {
            performRetirement(defaults: .standard)
            lock.lock()
            scheduled = false
            lock.unlock()
        }
    }

    /// Non-blocking compatibility entry point; executes retirement on the dedicated
    /// utility queue rather than synchronously on the main actor.
    public static func runIfNeeded(defaults: UserDefaults = .standard) {
        guard !defaults.bool(forKey: completedKey) else { return }
        if defaults === UserDefaults.standard {
            scheduleIfNeeded(delaySeconds: 0)
            return
        }
        nonisolated(unsafe) let targetDefaults = defaults
        queue.async {
            performRetirement(defaults: targetDefaults)
        }
    }

    private static func performRetirement(defaults: UserDefaults) {
        guard !defaults.bool(forKey: completedKey) else { return }

        let manager = CLLocationManager()
        switch manager.authorizationStatus {
        case .notDetermined, .denied, .restricted:
            // Fresh installs and unauthorized sessions cannot have active geofences;
            // skip `monitoredRegions` to avoid a blocking sync XPC call to locationd.
            defaults.set(true, forKey: completedKey)
            return
        case .authorizedAlways, .authorizedWhenInUse:
            break
        @unknown default:
            break
        }

        for region in manager.monitoredRegions where region is CLCircularRegion {
            manager.stopMonitoring(for: region)
        }
        defaults.set(true, forKey: completedKey)
    }
}

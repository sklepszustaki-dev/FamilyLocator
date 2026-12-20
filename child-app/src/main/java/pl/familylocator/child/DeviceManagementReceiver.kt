package pl.familylocator.child

import android.app.admin.DeviceAdminReceiver

/**
 * Explicit, user-approved device-management entry point. Android still shows
 * its own confirmation screen; this receiver cannot grant itself admin access.
 */
class DeviceManagementReceiver : DeviceAdminReceiver()

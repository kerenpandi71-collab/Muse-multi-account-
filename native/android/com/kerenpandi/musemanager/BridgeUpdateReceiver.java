package com.kerenpandi.musemanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/** Hasil PackageInstaller update sendiri; konfirmasi sistem ditampilkan ke pengguna. */
public final class BridgeUpdateReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.kerenpandi.musemanager.BRIDGE_UPDATE_STATUS";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        BridgeAuditLogger audit = new BridgeAuditLogger(context);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(confirm);
                    audit.log("update: konfirmasi sistem ditampilkan ke pengguna");
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                BridgeUpdateManager.clearPending(context);
                audit.log("update: install menimpa berhasil, data/profil tetap");
                Toast.makeText(context, "Update Muse Manager berhasil",
                        Toast.LENGTH_LONG).show();
                break;
            default: {
                String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                audit.log("update: install gagal status=" + status
                        + (message == null ? "" : " " + message));
                Toast.makeText(context,
                        "Update gagal" + (message == null ? "" : ": " + message),
                        Toast.LENGTH_LONG).show();
                break;
            }
        }
    }
}

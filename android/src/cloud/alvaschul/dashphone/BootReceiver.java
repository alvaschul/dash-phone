package cloud.alvaschul.dashphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            LogStore.add("Boot completed — starting Dash Phone (best-effort)");


            PhoneService.start(context);
            ConnectionManager.get().start(context);
        }
    }
}

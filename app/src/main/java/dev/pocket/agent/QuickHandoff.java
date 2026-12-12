package dev.pocket.agent;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import static dev.pocket.agent.QuickCommand.Action;
import static dev.pocket.agent.QuickCommand.Review;

/** Resolve one explicit component in the user's chosen default app. No implicit fallback. */
class QuickHandoff {
    String defaultPackage(Context context, Action action) {
        if (action == Action.SMS) return Telephony.Sms.getDefaultSmsPackage(context);
        TelecomManager telecom = context.getSystemService(TelecomManager.class);
        return telecom == null ? null : telecom.getDefaultDialerPackage();
    }

    String resolve(Context context, Action action, String number) {
        try {
            String role = defaultPackage(context, action);
            if (role == null || role.isEmpty()) return null;
            Intent probe = intent(action, number).setPackage(role);
            ResolveInfo target = context.getPackageManager().resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
            ActivityInfo info = target == null ? null : target.activityInfo;
            if (info == null || !role.equals(info.packageName) || !info.enabled || !info.exported
                    || (info.permission != null && context.checkSelfPermission(info.permission)
                        != PackageManager.PERMISSION_GRANTED)) return null;
            return new ComponentName(role, info.name).flattenToString();
        } catch (RuntimeException unavailable) { return null; }
    }

    private static Intent intent(Action action, String number) {
        if (!number.equals(QuickCommand.number(number))) throw new IllegalArgumentException();
        boolean dial = action == Action.DIAL;
        return new Intent(dial ? Intent.ACTION_DIAL : Intent.ACTION_SENDTO,
            Uri.fromParts(dial ? "tel" : "smsto", number, null));
    }

    static Intent prepare(Review review) {
        ComponentName handler = ComponentName.unflattenFromString(review.handler());
        if (handler == null) throw new IllegalArgumentException();
        Intent intent = intent(review.action(), review.phone().number()).setComponent(handler);
        if (review.action() == Action.SMS) {
            if (!QuickCommand.validBody(review.body())) throw new IllegalArgumentException();
            intent.putExtra("sms_body", review.body());
        }
        return intent;
    }
}

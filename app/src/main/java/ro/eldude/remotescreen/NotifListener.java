package ro.eldude.remotescreen;

import android.service.notification.NotificationListenerService;

/**
 * Nu citește notificările: există doar pentru că Android dă acces la playere (ce melodie e,
 * ⏮ ⏯ ⏭) numai aplicațiilor cu „Acces la notificări”.
 */
public class NotifListener extends NotificationListenerService {
}

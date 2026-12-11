# Privacy

Vesta stores an installation session and a paired device credential in Android Keystore-protected files that are excluded from backup.

## Away alarm

When you turn on "Report when I'm away", Vesta asks for location while the app is in use and then for location all the time. That second step is what Android requires before a home boundary can be watched with the app closed.

The home coordinate and the 150 metre boundary stay on this phone, in a Keystore-encrypted file. Vesta does not send the coordinate, does not put it in logs, and does not show it. The server receives only whether this phone is `home` or `away`.

Turning the report off or signing out deletes the stored home and stops the boundary watch. Unpairing the phone deletes the last place it observed and stops the boundary watch, but keeps the home for the same account on the same server, so that pairing again does not need it set again. After any of these, the server treats the phone as unknown once its last report grows stale.

## Alarm notifications

Alarm notifications are off until you turn them on in Settings. Vesta then asks Android for permission to show notifications. Only if you allow it does Vesta get a Firebase Cloud Messaging token. It sends that token to your hestia server with a random installation id, so that hestia can deliver alarm alerts to this phone. Vesta does not store the token itself, only a one-way fingerprint of the accepted registration, so a changed token is sent again.

The alert text comes from your hestia server and contains no sensor names. Google's Firebase Cloud Messaging service carries it to the phone.

Turning alarm notifications off, unpairing the phone, or signing out asks your hestia server to delete the registration, and then deletes the Firebase token. If your server can't be reached or refuses, the registration may stay there for a while; Firebase then rejects alerts sent to the deleted token, and your server drops it the next time it tries. If the Firebase token can't be deleted, Vesta keeps trying in the background. Builds without a Firebase configuration do not include alarm notifications.

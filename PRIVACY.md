# Privacy

Vesta stores an installation session and a paired device credential in Android Keystore-protected files that are excluded from backup.

## Away alarm

When you turn on "Report when I'm away", Vesta asks for location while the app is in use and then for location all the time. That second step is what Android requires before a home boundary can be watched with the app closed.

The home coordinate and the 150 metre boundary stay on this phone, in a Keystore-encrypted file. Vesta does not send the coordinate, does not put it in logs, and does not show it. The server receives only whether this phone is `home` or `away`.

Turning the report off, unpairing the phone, or signing out deletes the stored home and stops the boundary watch. After that, the server treats the phone as unknown once its last report grows stale.

package io.github.linghanliu.player;
import android.content.Context;
import amp.http.PasswordAccount;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;

/** Fixed owner-selected login, independent of previous editable accounts. */
final class SimpleWebAccount {
    static PasswordAccount read(Context context) throws IOException,GeneralSecurityException {
        android.content.SharedPreferences state=context.getSharedPreferences("fixed-web-account",Context.MODE_PRIVATE);
        if(!state.getBoolean("admin-v1",false)) {
            Files.deleteIfExists(new File(context.getNoBackupFilesDir(),"http-browser-sessions").toPath());
            if(!state.edit().putBoolean("admin-v1",true).commit())
                throw new IOException("Could not initialize fixed login.");
        }
        return PasswordAccount.fixedAdministratorAccount();
    }
}

package vn.nhom11.bittorrent.shared;

import java.text.Normalizer;
import java.util.Locale;

/** Export names only: never mutate names already used to derive torrent identities. */
public final class SafeFileNames {
    private SafeFileNames() {}
    public static String forDownload(String name) {
        if(name==null)return "download";
        String normalized=Normalizer.normalize(name,Normalizer.Form.NFC);
        var result=new StringBuilder();
        normalized.codePoints().forEach(c->result.appendCodePoint(Character.isISOControl(c)
                || Character.getType(c)==Character.FORMAT || "<>:\"/\\|?*".indexOf(c)>=0 ? '_' : c));
        String safe=result.toString().strip().replaceAll("[. ]+$", "");
        if(safe.length()>200) {
            int end=Character.isHighSurrogate(safe.charAt(199))?199:200;
            safe=safe.substring(0,end).replaceAll("[. ]+$", "");
        }
        if(safe.isBlank())return "download";
        if(reserved(safe))safe="_"+safe;
        return safe;
    }
    public static String forPublish(String name) {
        if(name==null || name.isBlank() || name.length()>200)throw new IllegalArgumentException("Invalid file name");
        String normalized=Normalizer.normalize(name,Normalizer.Form.NFC);
        if(!normalized.equals(forDownload(normalized)))throw new IllegalArgumentException("Invalid file name");
        return normalized;
    }
    private static boolean reserved(String name) {
        String stem=name.split("\\.",2)[0].stripTrailing().toUpperCase(Locale.ROOT);
        return stem.matches("CON|PRN|AUX|NUL|CLOCK\\$|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³]");
    }
}

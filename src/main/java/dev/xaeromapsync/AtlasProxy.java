package dev.xaeromapsync;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

record AtlasProxy(String scheme, String host, int port, String user, String password) {
    private static final Pattern ADDRESS = Pattern.compile("(\\[[^\\]\\s]+\\]|[^:/@\\s]+):(\\d{1,5})(?::([^:]+):(.+))?");

    static AtlasProxy parse(String setting) {
        String address = setting.trim();
        int separator = address.indexOf("://");
        String scheme = separator < 0 ? "http" : address.substring(0, separator).toLowerCase(Locale.ROOT);
        if (scheme.equals("socks5h")) scheme = "socks5";
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("socks5")) throw invalid();
        if (separator >= 0) address = address.substring(separator + 3);
        if (separator >= 0 && address.endsWith("/")) address = address.substring(0, address.length() - 1);
        String user = null, password = null;
        var match = ADDRESS.matcher(address);
        if (!match.matches()) {
            int at = address.lastIndexOf('@');
            if (at < 0) throw invalid();
            String credentials;
            try {
                credentials = URI.create("http://" + address.substring(0, at) + "@localhost").getUserInfo();
            } catch (IllegalArgumentException ex) {
                throw invalid();
            }
            int colon = credentials == null ? -1 : credentials.indexOf(':');
            if (colon < 1) throw invalid();
            user = credentials.substring(0, colon);
            password = credentials.substring(colon + 1);
            match = ADDRESS.matcher(address.substring(at + 1));
            if (!match.matches() || match.group(3) != null) throw invalid();
        }
        String host = match.group(1).replace("[", "").replace("]", "");
        int port = Integer.parseInt(match.group(2));
        if (user == null) {
            user = match.group(3);
            password = match.group(4);
        }
        if (port < 1 || port > 65535 || user != null && (user.isBlank() || password.isEmpty()
                || user.chars().anyMatch(Character::isISOControl) || password.chars().anyMatch(Character::isISOControl))) throw invalid();
        return new AtlasProxy(scheme, host, port, user, password);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Atlas proxy address");
    }
}

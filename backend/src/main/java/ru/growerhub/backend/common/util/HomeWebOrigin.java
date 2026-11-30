package ru.growerhub.backend.common.util;

import java.net.URI;
import ru.growerhub.backend.common.contract.DomainException;

public final class HomeWebOrigin {
    private HomeWebOrigin() {}

    public static String require(String text) {
        try {
            URI uri = URI.create(text);
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())) || uri.getPort()==0 || uri.getPort()>65535)
                throw new IllegalArgumentException();
            String[] octets = uri.getHost().split("\\.",-1);
            if (octets.length!=4) throw new IllegalArgumentException();
            int[] ip = new int[4];
            for (int i=0; i<4; i++) {
                if (!octets[i].matches("0|[1-9][0-9]{0,2}") || (ip[i]=Integer.parseInt(octets[i]))>255)
                    throw new IllegalArgumentException();
            }
            if (!(ip[0]==10 || ip[0]==172 && ip[1]>=16 && ip[1]<=31 || ip[0]==192 && ip[1]==168))
                throw new IllegalArgumentException();
            return "https://"+String.join(".",octets)+(uri.getPort()>0 && uri.getPort()!=443 ? ":"+uri.getPort() : "");
        } catch (RuntimeException e) { throw new DomainException("bad_request","Для домашнего входа нужен HTTPS-адрес в локальной сети"); }
    }

    public static String optional(String text) {
        try { return require(text); }
        catch (DomainException e) { return null; }
    }
}

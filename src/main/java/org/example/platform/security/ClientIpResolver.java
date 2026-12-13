package org.example.platform.security;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

public final class ClientIpResolver {
    private static final ClientIpResolver TRUST_NONE = new ClientIpResolver(List.of());

    private final List<CidrRule> trustedProxies;

    private ClientIpResolver(List<CidrRule> trustedProxies) {
        this.trustedProxies = List.copyOf(trustedProxies);
    }

    public static ClientIpResolver trustNone() {
        return TRUST_NONE;
    }

    public static ClientIpResolver fromCsv(String trustedProxiesCsv) {
        if (trustedProxiesCsv == null || trustedProxiesCsv.isBlank()) {
            return TRUST_NONE;
        }
        List<CidrRule> rules = new ArrayList<>();
        for (String raw : trustedProxiesCsv.split(",")) {
            String token = raw.trim();
            if (!token.isEmpty()) {
                rules.add(CidrRule.parse(token));
            }
        }
        return rules.isEmpty() ? TRUST_NONE : new ClientIpResolver(rules);
    }

    public String resolve(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || remoteAddr.isBlank() || trustedProxies.isEmpty()) {
            return remoteAddr == null ? "" : remoteAddr;
        }
        InetAddress remoteIp = parseIpLiteral(remoteAddr);
        if (remoteIp == null || !isTrusted(remoteIp)) {
            return remoteAddr;
        }

        List<String> forwardedChain = extractForwardedChain(request);
        for (int i = forwardedChain.size() - 1; i >= 0; i--) {
            InetAddress hop = parseIpLiteral(forwardedChain.get(i));
            if (hop == null) {
                return remoteAddr;
            }
            if (!isTrusted(hop)) {
                return hop.getHostAddress();
            }
        }
        return remoteAddr;
    }

    private boolean isTrusted(InetAddress address) {
        for (CidrRule rule : trustedProxies) {
            if (rule.matches(address)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractForwardedChain(HttpServletRequest request) {
        List<String> chain = new ArrayList<>();
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        if (headers == null) {
            return chain;
        }
        while (headers.hasMoreElements()) {
            String header = headers.nextElement();
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String part : header.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    chain.add(trimmed);
                }
            }
        }
        return chain;
    }

    private static InetAddress parseIpLiteral(String raw) {
        if (raw == null) {
            return null;
        }
        String candidate = raw.trim();
        if (candidate.isEmpty()) {
            return null;
        }
        if (candidate.startsWith("[") && candidate.endsWith("]") && candidate.length() > 2) {
            candidate = candidate.substring(1, candidate.length() - 1);
        }
        int zoneIndex = candidate.indexOf('%');
        if (zoneIndex > 0) {
            candidate = candidate.substring(0, zoneIndex);
        }

        if (candidate.indexOf(':') >= 0) {
            for (int i = 0; i < candidate.length(); i++) {
                char c = candidate.charAt(i);
                boolean ok = (c >= '0' && c <= '9')
                        || (c >= 'a' && c <= 'f')
                        || (c >= 'A' && c <= 'F')
                        || c == ':' || c == '.';
                if (!ok) {
                    return null;
                }
            }
            try {
                return InetAddress.getByName(candidate);
            } catch (UnknownHostException e) {
                return null;
            }
        }

        String[] parts = candidate.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            bytes[i] = (byte) value;
        }
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private record CidrRule(byte[] network, int prefixLength) {
        static CidrRule parse(String token) {
            String[] parts = token.split("/", -1);
            if (parts.length > 2) {
                throw new IllegalArgumentException("Invalid trusted proxy entry: " + token);
            }
            InetAddress address = parseIpLiteral(parts[0]);
            if (address == null) {
                throw new IllegalArgumentException("Invalid trusted proxy IP: " + token);
            }
            byte[] bytes = address.getAddress();
            int maxBits = bytes.length * 8;
            int prefix = maxBits;
            if (parts.length == 2) {
                try {
                    prefix = Integer.parseInt(parts[1].trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid trusted proxy CIDR prefix: " + token, e);
                }
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalArgumentException("Trusted proxy CIDR prefix out of range: " + token);
                }
            }
            return new CidrRule(bytes, prefix);
        }

        boolean matches(InetAddress candidate) {
            byte[] target = candidate.getAddress();
            if (target.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (target[i] != network[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLength % 8;
            if (remainingBits == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainingBits);
            return (target[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}

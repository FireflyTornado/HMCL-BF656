// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * @author Glavo
 */
public final class ServerAddress {
    private static final char USER_CHARACTER = '@';
    private static final int DEFAULT_MINECRAFT_SERVER_PORT = 25565;

    private transient final @NotNull HostAndPort hostAndPort;
    private transient final @NotNull Map<String, String> queryProperties;
    private final boolean includeParameterContent;
    /// Whether the address syntax omits a port separator and has no IPv6 literal.
    private transient final boolean allowsSrvLookup;

    // original address.
    private final @NotNull String rawAddress;

    /// Stores the parsed endpoint separately from connection parameters.
    private ServerAddress(
            @NotNull HostAndPort hostAndPort,
            @NotNull Map<String, String> queryProperties,
            boolean includeParameterContent,
            boolean allowsSrvLookup,
            @NotNull String rawAddress
    ) {
        this.hostAndPort = hostAndPort;
        this.queryProperties = Collections.unmodifiableMap(queryProperties);
        this.includeParameterContent = includeParameterContent;
        this.allowsSrvLookup = allowsSrvLookup;
        this.rawAddress = rawAddress;
    }

    /// Parses a saved server address, including optional connection parameters.
    /// @throws IllegalArgumentException if the raw address is invalid
    public static @NotNull ServerAddress parse(@NotNull final String rawAddress) {
        boolean includeParameterContent = false;
        String input = rawAddress;
        try {
            input = input.trim();

            Map<String, String> queryProperties = new LinkedHashMap<>();

            // parse query properties
            int queryStart = input.lastIndexOf('?');
            if (queryStart != -1) {
                includeParameterContent = true;
                String queryPropertyStr = input.substring(queryStart + 1);

                for (Pair<String, String> pair : NetworkUtils.parseQuery(queryPropertyStr, true)) {
                    queryProperties.put(pair.key(), pair.value() == null ? "" : pair.value());
                }

                input = input.substring(0, queryStart);
            }

            int atEnd = input.indexOf(USER_CHARACTER);
            if (atEnd != -1) {
                includeParameterContent = true;
                String value = input.substring(0, atEnd);
                queryProperties.put("_id", value);

                input = input.substring(atEnd + 1);
            }

            return new ServerAddress(HostAndPort.parse(input, DEFAULT_MINECRAFT_SERVER_PORT),
                    queryProperties, includeParameterContent, input.indexOf(':') < 0, rawAddress);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse URL " + rawAddress, e);
        }
    }

    public @NotNull String getRawAddress() {
        return rawAddress;
    }

    public @NotNull HostAndPort getHostAndPort() {
        return hostAndPort;
    }

    /// Reports whether the address syntax permits SRV lookup, ignoring connection parameters.
    public boolean allowsSrvLookup() {
        return allowsSrvLookup;
    }

    public @NotNull Map<String, String> getQueryProperties() {
        return queryProperties;
    }

    @Override
    public String toString() {
        return "ServerAddress{" +
                "rawAddress='" + rawAddress + '\'' +
                '}';
    }

    public boolean isIncludeParameterContent() {
        return includeParameterContent;
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        ServerAddress that = (ServerAddress) o;
        return Objects.equals(rawAddress, that.rawAddress);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(rawAddress);
    }
}

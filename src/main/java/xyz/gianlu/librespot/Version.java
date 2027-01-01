/*
 * Copyright 2021 devgianlu
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package xyz.gianlu.librespot;

import org.jetbrains.annotations.NotNull;

import java.util.Locale;

import static com.spotify.Keyexchange.*;

/**
 * @author Gianlu
 */
public class Version {
    private static final String VERSION;
    private static final String VERSION_STRING;
    private static final String OS;
    private static final Platform PLATFORM;
    private static final BuildInfo STANDARD_BUILD_INFO;

    static {
        String osName = System.getProperty("os.name");
        OS = osName != null ? osName.toLowerCase(Locale.ROOT) : "linux";

        Package pkg = Version.class.getPackage();
        String version = pkg != null ? pkg.getImplementationVersion() : null;
        if (version == null && pkg != null) version = pkg.getSpecificationVersion();
        VERSION = version != null ? version : "0.3.0";
        VERSION_STRING = "librespot-java " + VERSION;

        if (OS.contains("win"))
            PLATFORM = Platform.PLATFORM_WIN32_X86;
        else if (OS.contains("mac"))
            PLATFORM = Platform.PLATFORM_OSX_X86;
        else
            PLATFORM = Platform.PLATFORM_LINUX_X86;

        STANDARD_BUILD_INFO = BuildInfo.newBuilder()
                .setProduct(Product.PRODUCT_CLIENT)
                .addProductFlags(ProductFlags.PRODUCT_FLAG_NONE)
                .setPlatform(PLATFORM)
                .setVersion(127700358)
                .build();
    }

    @NotNull
    public static Platform platform() {
        return PLATFORM;
    }

    @NotNull
    public static String versionNumber() {
        return VERSION;
    }

    @NotNull
    public static String versionString() {
        return VERSION_STRING;
    }

    @NotNull
    public static String systemInfoString() {
        return VERSION_STRING + "; Java " + System.getProperty("java.version") + "; " + System.getProperty("os.name");
    }

    /**
     * @return A {@link BuildInfo} object identifying a standard client.
     */
    @NotNull
    public static BuildInfo standardBuildInfo() {
        return STANDARD_BUILD_INFO;
    }
}

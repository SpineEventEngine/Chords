/*
 * Copyright 2026, TeamDev. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Redistribution and use in source and/or binary forms, with or without
 * modification, must retain the above copyright notice and the following
 * disclaimer.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
 * "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
 * LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
 * A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
 * OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

/**
 * Settings shared by the Dokka and Javadoc API documentation.
 *
 * The names match the `DocumentationSettings` object of the shared `config` build,
 * so adopting its `buildSrc` later replaces this object without call-site changes.
 */
object DocumentationSettings {

    /**
     * Links to the Java SE API specification published by
     * [OpenJDK](https://openjdk.org/projects/jdk/).
     *
     * Dokka links to Oracle's JDK documentation by default.
     * Chords links its Dokka and Javadoc output to the specification published by OpenJDK.
     */
    object JavaApi {

        /**
         * Obtains the root URL of the Java SE API specification of the given [version].
         */
        fun url(version: Int): String =
            "https://cr.openjdk.org/~iris/se/$version/latestSpec/api/"

        /**
         * Obtains the URL of the `element-list` file of the Java SE API specification
         * of the given [version].
         *
         * The file lists the modules and packages the specification documents,
         * which Dokka needs to resolve links to them.
         */
        fun elementListUrl(version: Int): String = "${url(version)}element-list"
    }
}

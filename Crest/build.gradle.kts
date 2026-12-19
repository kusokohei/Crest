// Use an integer for CloudStream plugin version numbers.
version = 11

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Provided by the CloudStream host at runtime (its own settings sheets use it).
    // compileOnly keeps Material out of the .cs3 package.
    compileOnly("com.google.android.material:material:1.12.0")
}

cloudstream {
    description = "Crest NSFW CloudStream extension"
    authors = listOf("crest")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 3

    // Every item is a single NSFW video; titles containing "Web Series" are still
    // single-video detail pages, matching the Uncutmaza extension metadata.
    tvTypes = listOf("NSFW")

    language = "en"
}

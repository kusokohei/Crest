// Use an integer for CloudStream plugin version numbers.
version = 3

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

cloudstream {
    description = "Crest CloudStream extension"
    authors = listOf("crest")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 3

    // Update this list to match the exact content types served by your site.
    tvTypes = listOf("Movie", "TvSeries")

    language = "en"
}

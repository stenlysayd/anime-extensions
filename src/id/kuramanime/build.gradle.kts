plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Kuramanime"
    className = "Kuramanime"
    versionCode = 31
    contentWarning = ContentWarning.SAFE
    libVersion = "14"
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:megaextractor"))
}

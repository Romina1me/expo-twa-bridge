const { withAppBuildGradle } = require('expo/config-plugins');

const KEYSTORE_PROPS_BLOCK = `def keystorePropertiesFile = rootProject.file("../keystore.properties")
if (!keystorePropertiesFile.exists()) {
    throw new GradleException("keystore.properties not found at " + keystorePropertiesFile + ". It is required to sign this app with the figfit keystore so TWA verification (assetlinks.json) matches.")
}
def keystoreProperties = new Properties()
keystoreProperties.load(new FileInputStream(keystorePropertiesFile))

android {`;

const FIGFIT_SIGNING_CONFIG = `    signingConfigs {
        figfit {
            storeFile rootProject.file("../" + keystoreProperties['storeFile'])
            storePassword keystoreProperties['storePassword']
            keyAlias keystoreProperties['keyAlias']
            keyPassword keystoreProperties['keyPassword']
        }`;

/**
 * Signs every build type with the figfit keystore (example/figfit.keystore,
 * credentials in example/keystore.properties) so the installed app's signature
 * matches the SHA-256 fingerprint declared in assetlinks.json.
 *
 * The Expo template signs `release` with the debug keystore, whose SHA-256 does
 * not match assetlinks.json. That makes Digital Asset Links verification fail
 * in release builds even though the file is correct, so every build type must
 * use the figfit key.
 */
const withFigfitSigning = (config) =>
  withAppBuildGradle(config, (config) => {
    let contents = config.modResults.contents;

    if (!contents.includes('keystorePropertiesFile')) {
      if (!contents.includes('\nandroid {')) {
        throw new Error(
          'withFigfitSigning: could not find the `android {` block in android/app/build.gradle'
        );
      }
      contents = contents.replace('\nandroid {', `\n${KEYSTORE_PROPS_BLOCK}`);
    }

    if (!contents.includes('signingConfigs.figfit')) {
      if (!contents.includes('    signingConfigs {')) {
        throw new Error(
          'withFigfitSigning: could not find the `signingConfigs {` block in android/app/build.gradle'
        );
      }
      contents = contents.replace('    signingConfigs {', FIGFIT_SIGNING_CONFIG);
    }

    // Replace every build type's signing config, including release.
    contents = contents.replace(
      /signingConfig signingConfigs\.debug/g,
      'signingConfig signingConfigs.figfit'
    );

    config.modResults.contents = contents;
    return config;
  });

module.exports = withFigfitSigning;

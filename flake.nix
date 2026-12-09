{
  description = "kirizuku-api build environment";

  inputs = {
    nixpkgs.url = "https://channels.nixos.org/nixpkgs-unstable/nixexprs.tar.zst";
    rust-overlay = {
      url = "github:oxalica/rust-overlay";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs =
    { nixpkgs, rust-overlay, ... }:
    let
      systems = [
        "aarch64-darwin"
        "x86_64-darwin"
        "aarch64-linux"
        "x86_64-linux"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f system);
    in
    {
      devShells = forAllSystems (
        system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config.allowUnfree = true;
            overlays = [ rust-overlay.overlays.default ];
          };

          # The pinned nightly, from the same file rustup would read; -Z build-std needs nightly and rust-src.
          rust = pkgs.rust-bin.fromRustupToolchainFile ./rust-toolchain.toml;

          # Keep JDK/Android SDK/CMake/NDK versions in sync with build.gradle.kts and kish/build.gradle.kts.
          jdk = pkgs.temurin-bin-21;

          androidEnv = pkgs.callPackage "${pkgs.path}/pkgs/development/mobile/androidenv" {
            inherit pkgs;
            licenseAccepted = true;
          };

          android = androidEnv.composeAndroidPackages {
            platformVersions = [ "37" ];
            buildToolsVersions = [ "36.0.0" ];
            cmakeVersions = [ "3.22.1" ];
            includeNDK = true;
            ndkVersion = "29.0.14206865";
            includeEmulator = false;
            includeSystemImages = false;
          };

          sdk = android.androidsdk;
          sdkRoot = "${sdk}/libexec/android-sdk";
          ndkRoot = "${sdkRoot}/ndk/29.0.14206865";
          # The NDK ships its host tools for x86_64 only (Rosetta on Apple silicon).
          ndkHost = if pkgs.stdenv.hostPlatform.isDarwin then "darwin" else "linux";
          ndkBin = "${ndkRoot}/toolchains/llvm/prebuilt/${ndkHost}-x86_64/bin";
          # The NDK's own clang-format, the same LLVM as the NDK's compiler. A package of its own, so it comes before
          # the stdenv's clang tools on PATH.
          ndkClangTools = pkgs.runCommand "ndk-clang-tools" { } ''
            mkdir -p $out/bin
            ln -s ${ndkBin}/clang-format $out/bin/
          '';
        in
        {
          default = pkgs.mkShell {
            name = "kirizuku-api";

            packages = [
              jdk
              sdk
              pkgs.gradle_9
              pkgs.ninja
              pkgs.git
              # kish's natives (kish/src/main/rust), built by AGP's CMake through Corrosion
              rust
              pkgs.corrosion
              pkgs.cargo-deny
              pkgs.cargo-machete
              # Linters and formatters (README, "Checks")
              ndkClangTools
              pkgs.detekt
              pkgs.ktfmt
              pkgs.shellcheck
              pkgs.shfmt
              pkgs.nixfmt
              pkgs.osv-scanner
            ];

            JAVA_HOME = "${jdk}";
            ANDROID_HOME = sdkRoot;
            ANDROID_SDK_ROOT = sdkRoot;
            ANDROID_NDK_ROOT = ndkRoot;
            # find_package(Corrosion) in AGP's CMake, which is the SDK's and has no Nix setup hook.
            Corrosion_ROOT = "${pkgs.corrosion}";

            shellHook = ''
              if [ ! -f local.properties ]; then
                printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
              fi
            '';
          };
        }
      );
    };
}

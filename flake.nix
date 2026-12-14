{
  description = "kmet on Babashka, with the kmet-extensions collection";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
    kmet = {
      url = "github:kmetia/kmet-agent/v0.6.1";
      flake = false;
    };
    # Libraries upstream kmet v0.6.1 split into their own repositories. Each
    # input is pinned to the :git/sha in kmet's deps.edn; keep them in lockstep
    # with the kmet tag above when updating.
    loader = {
      url = "github:kmetia/loader/051a65af66a2657006730250417b78f55d9355ff";
      flake = false;
    };
    reakt = {
      url = "github:kmetia/reakt/e1e93d384906b208b40106f6035e6186d6ba843c";
      flake = false;
    };
    hikap = {
      url = "github:kmetia/hikap/f9db3d61ae0d0bc9dbaee1d47158e56daecfb2c6";
      flake = false;
    };
    srce = {
      url = "github:kmetia/srce/b3e78d4a70385d71237a517421345cc01ba09c27";
      flake = false;
    };
    tk = {
      url = "github:kmetia/tk/f70782c15b1a6a7d48ce82a852b53192fe7e00b3";
      flake = false;
    };
    tui = {
      url = "github:kmetia/tui/33ed722557adda6d5bdee48b097cb90110aa1e45";
      flake = false;
    };
    host = {
      url = "github:kmetia/host/60fe289c5a8323ad82bebd0581d713b4e56f0dcb";
      flake = false;
    };
    net = {
      url = "github:kmetia/net/0add4ca3f8e245376167d0df3d18a086d3be062f";
      flake = false;
    };
    mcp = {
      url = "github:kmetia/mcp/69d171aae0d29815ec3315e3a0b7b348d974e586";
      flake = false;
    };
    ai = {
      url = "github:kmetia/ai/c81ca1cb15e943e54b6753570fb3bfaa307f4c37";
      flake = false;
    };
    sklop = {
      url = "github:kmetia/sklop/83aa45fcdae75b2b6546878aaf2e2bbeb55a554c";
      flake = false;
    };
  };

  outputs = { self, nixpkgs, kmet, loader, reakt, hikap, srce, tk, tui, host, net, mcp, ai, sklop }:
    let
      # Sibling library checkouts, in the order bb.edn lists them.
      libs = { inherit loader reakt hikap srce tk tui host net mcp ai sklop; };
      libNames = builtins.attrNames libs;
      systems = [ "x86_64-linux" "aarch64-linux" "x86_64-darwin" "aarch64-darwin" ];
      forAllSystems = nixpkgs.lib.genAttrs systems;
      perSystem = system:
        let
          pkgs = import nixpkgs { inherit system; };
          # nixpkgs-unstable still ships Babashka 1.13.229; kmet v0.6.1 needs
          # >= 1.13.231 (bb.edn :min-bb-version). Use the upstream release
          # binaries until nixpkgs catches up.
          bbAsset = {
            x86_64-linux = { name = "linux-amd64-static"; hash = "sha256-mrQhHoVwBEzg2SUhOT7jihWlrKy/aU+czpiojFzcv6g="; };
            aarch64-linux = { name = "linux-aarch64-static"; hash = "sha256-6K7IQ0UJxJvJtgj2dKhZy7R5umLpLnDXMBYGi/zjd6I="; };
            x86_64-darwin = { name = "macos-amd64"; hash = "sha256-5Sfs0S+hPFsVjQmZP7sN6ImSJAPHaBjsvrAHgptkcO0="; };
            aarch64-darwin = { name = "macos-aarch64"; hash = "sha256-/k0bss+KVjIJMoz8TrP5ksKM+WfG2rVg2HPAWo4eVJc="; };
          }.${system};
          babashka = pkgs.stdenvNoCC.mkDerivation {
            pname = "babashka";
            version = "1.13.231";
            src = pkgs.fetchurl {
              url = "https://github.com/babashka/babashka/releases/download/v1.13.231/babashka-1.13.231-${bbAsset.name}.tar.gz";
              inherit (bbAsset) hash;
            };
            sourceRoot = ".";
            dontFixup = true; # Release binaries are self-contained; never patch.
            installPhase = ''
              mkdir -p "$out/bin"
              install -m755 bb "$out/bin/bb"
            '';
          };
          extensionNames = builtins.filter
            (name: (builtins.readDir ./extensions).${name} == "directory"
              && builtins.pathExists (./extensions + "/${name}/src/extension.edn"))
            (builtins.attrNames (builtins.readDir ./extensions));
          # Resolve precisely the pinned host's bb.edn dependencies. This is a
          # fixed-output fetch: the subsequent build and launcher need no Maven.
          maven = pkgs.stdenvNoCC.mkDerivation {
            name = "kmet-bb-maven";
            src = kmet;
            nativeBuildInputs = [ babashka pkgs.clojure pkgs.cacert ];
            buildPhase = ''
              export HOME="$TMPDIR/home"
              mkdir -p "$HOME" "$out"
              # The kmet/* entries are sibling checkouts (:local/root); they come
              # from the pinned flake inputs, so only third-party Maven
              # coordinates are resolved here.
              bb --config /dev/null -e '(require (quote clojure.edn)) (spit "deps.edn" (pr-str {:deps (into {} (remove (fn [[lib _]] (= "kmet" (namespace lib)))) (:deps (clojure.edn/read-string (slurp "bb.edn"))))}))'
              clojure -Srepro -Sdeps "{:mvn/local-repo \"$out\"}" -Spath
              find "$out" -type f \( -name '*.lastUpdated' -o -name '*.part*' -o -name '*.lock' -o -name '_remote.repositories' \) -delete
            '';
            installPhase = "true";
            outputHashMode = "recursive";
            outputHashAlgo = "sha256";
            outputHash = "sha256-pmbPp2Izt8KpZBlHXymeDcDv8k4Pw/AGYR0FskjqqAM=";
          };
          staticBabashka = pkgs.fetchurl {
            url = "https://github.com/babashka/babashka/releases/download/v1.13.231/babashka-1.13.231-linux-amd64-static.tar.gz";
            hash = "sha256-mrQhHoVwBEzg2SUhOT7jihWlrKy/aU+czpiojFzcv6g=";
          };
          standalone = pkgs.stdenvNoCC.mkDerivation {
            pname = "kmet-extensions-standalone";
            version = "0.6.1";
            nativeBuildInputs = [ babashka ];
            dontUnpack = true;
            dontFixup = true; # Never patch the static ELF or its appended ZIP.
            allowedReferences = [ ]; # Fail if a Nix store dependency leaks in.
            buildPhase = ''
              tar xf ${staticBabashka}
              TZ=UTC bb --config /dev/null ${./scripts/package-standalone.bb} \
                ${host}/share/kmet/kmet.jar ${self} payload.jar
              mkdir -p "$out/bin"
              cat bb payload.jar > "$out/bin/kmet-extensions"
              chmod +x "$out/bin/kmet-extensions"
            '';
            installPhase = "true";
          };
          host = pkgs.stdenvNoCC.mkDerivation {
            pname = "kmet-bb";
            version = "0.6.1";
            src = kmet;
            nativeBuildInputs = [ babashka ];
            buildPhase = ''
              export HOME="$TMPDIR/home"
              mkdir -p "$HOME"
              # --classpath bypasses bb.edn dependency resolution entirely.
              cp=$(find ${maven} -name '*.jar' -print | paste -sd:)
              libs="${pkgs.lib.concatMapStringsSep ":" (name: "${libs.${name}}/src") libNames}"
              roots=$(bb --config /dev/null -e '(require (quote clojure.edn) (quote clojure.string)) (println (clojure.string/join ":" (:paths (clojure.edn/read-string (slurp "bb.edn")))))')
              bb --config /dev/null --classpath "$roots:$libs:$cp" -e '(require (quote kmet.tasks.build) (quote kmet.app.version)) (with-redefs [kmet.app.version/checkout-version (constantly "v0.6.1")] (kmet.tasks.build/uberjar*))'
            '';
            installPhase = ''
              mkdir -p "$out/share/kmet"
              cp target/uberjar-bb.jar "$out/share/kmet/kmet.jar"
            '';
          };
          launcher = pkgs.writeText "kmet-extensions.bb" ''
            (require '[kmet.app.packages :as packages]
                     '[kmet.app.core :as core])

            ;; Add immutable extension paths to the loaded configuration only;
            ;; never write the user's settings or change the project cwd.
            (let [resolve-items packages/resolve-package-items
                  paths [${pkgs.lib.concatMapStringsSep " " (name: ''"${self}/extensions/${name}"'') extensionNames}]]
              (with-redefs [packages/resolve-package-items
                            (fn [user-settings & args]
                              (apply resolve-items
                                     (update user-settings :extensions
                                             #(vec (distinct (concat paths %))))
                                     args))]
                (apply core/-main *command-line-args*)))
          '';
          package = pkgs.writeShellApplication {
            name = "kmet-extensions";
            runtimeInputs = [ babashka pkgs.gitMinimal pkgs.bash pkgs.ripgrep ];
            text = ''
              exec bb --config /dev/null --classpath ${host}/share/kmet/kmet.jar ${launcher} "$@"
            '';
          };
        in {
          inherit package standalone;
          portableSmoke = pkgs.runCommand "kmet-extensions-portable-smoke" { } ''
            mkdir -p home scratch
            export HOME="$PWD/home"
            export TMPDIR="$PWD/scratch"
            cp ${standalone}/bin/kmet-extensions ./kmet-extensions
            env PATH=/nonexistent ./kmet-extensions --version | grep -Fx 'kmet v0.6.1'
            env PATH=/nonexistent ./kmet-extensions --help | grep -F 'Usage: kmet'
            test -z "$(ls -A scratch)"
            touch "$out"
          '';
          smoke = pkgs.runCommand "kmet-extensions-smoke" { } ''
            export HOME="$TMPDIR/home"
            mkdir -p "$HOME"
            ${package}/bin/kmet-extensions --version | grep -Fx 'kmet v0.6.1'
            ${package}/bin/kmet-extensions --help | grep -F 'Usage: kmet'
            touch "$out"
          '';
        };
    in {
      packages = forAllSystems (system:
        let built = perSystem system;
        in { launcher = built.package; default = built.package; }
          // nixpkgs.lib.optionalAttrs (system == "x86_64-linux") { standalone = built.standalone; });
      checks = forAllSystems (system:
        { startup = (perSystem system).smoke; }
        // nixpkgs.lib.optionalAttrs (system == "x86_64-linux") {
          standalone = (perSystem system).portableSmoke;
        });
      apps = forAllSystems (system: {
        default = {
          type = "app";
          meta.description = "Run pinned kmet on Babashka with all seven extensions";
          program = "${self.packages.${system}.launcher}/bin/kmet-extensions";
        };
      });
    };
}

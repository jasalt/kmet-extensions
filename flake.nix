{
  description = "kmet on Babashka, with the kmet-extensions collection";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
    kmet = {
      url = "github:kmetia/kmet-agent/v0.6.4";
      flake = false;
    };
    # Libraries upstream kmet split into their own repositories. Each
    # input is pinned to the :git/sha in kmet's deps.edn; keep them in lockstep
    # with the kmet tag above when updating.
    loader = {
      url = "github:kmetia/loader/051a65af66a2657006730250417b78f55d9355ff";
      flake = false;
    };
    reakt = {
      url = "github:kmetia/reakt/51be5d0636cfa209f1066b647ddf66c1a130a91e";
      flake = false;
    };
    hikap = {
      url = "github:kmetia/hikap/7f348fdbe63bcee1d0df721b4887d560d25f97cd";
      flake = false;
    };
    srce = {
      url = "github:kmetia/srce/09b069321aaabe1907cae4be3fdd30aa35126a6d";
      flake = false;
    };
    tui = {
      url = "github:kmetia/tui/a269eeceff9940464f47f1b71a0e1ca2db59bf03";
      flake = false;
    };
    host = {
      url = "github:kmetia/host/b6316ee7253e11d2f6132beb7d884d93491977f2";
      flake = false;
    };
    net = {
      url = "github:kmetia/net/79efd39715c5491eb1e01594c310e0f8d7f94309";
      flake = false;
    };
    mcp = {
      url = "github:kmetia/mcp/eed13b593303ed98392473a27b5295a7467d56c4";
      flake = false;
    };
    ai = {
      url = "github:kmetia/ai/aba5418c49d9d8b01ed930f3e8c62e391415c08c";
      flake = false;
    };
    sklop = {
      url = "github:kmetia/sklop/d65775f81d678cc55e11b0284439d1473e5dfb24";
      flake = false;
    };
  };

  outputs = { self, nixpkgs, kmet, loader, reakt, hikap, srce, tui, host, net, mcp, ai, sklop }:
    let
      # Sibling library checkouts, in the order bb.edn lists them.
      libs = { inherit loader reakt hikap srce tui host net mcp ai sklop; };
      libNames = builtins.attrNames libs;
      systems = [ "x86_64-linux" "aarch64-linux" "x86_64-darwin" "aarch64-darwin" ];
      forAllSystems = nixpkgs.lib.genAttrs systems;
      perSystem = system:
        let
          pkgs = import nixpkgs { inherit system; };
          # nixpkgs-unstable still ships Babashka 1.13.229; kmet v0.6.4 needs
          # >= 1.13.232 (bb.edn :min-bb-version). Use the upstream release
          # binaries until nixpkgs catches up.
          bbAsset = {
            x86_64-linux = { name = "linux-amd64-static"; hash = "sha256-N/rJ5G42xmdakRVPBHwZ1ZJAhcn5uZyT9gLbbDZx5XE="; };
            aarch64-linux = { name = "linux-aarch64-static"; hash = "sha256-xkN8rbsV4GSL6CnmIPh4voOee+6/P5Da+0igHUilDfw="; };
            x86_64-darwin = { name = "macos-amd64"; hash = "sha256-HiqC1afxS92pQhxdWnpVdzb5yuyRGBZW7sGiXPk7YJo="; };
            aarch64-darwin = { name = "macos-aarch64"; hash = "sha256-Go9e0GVBDZIJ0JdhPltvM2hrTN9mWyJUIk2M/TmVqVk="; };
          }.${system};
          babashka = pkgs.stdenvNoCC.mkDerivation {
            pname = "babashka";
            version = "1.13.232";
            src = pkgs.fetchurl {
              url = "https://github.com/babashka/babashka/releases/download/v1.13.232/babashka-1.13.232-${bbAsset.name}.tar.gz";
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
            url = "https://github.com/babashka/babashka/releases/download/v1.13.232/babashka-1.13.232-linux-amd64-static.tar.gz";
            hash = "sha256-N/rJ5G42xmdakRVPBHwZ1ZJAhcn5uZyT9gLbbDZx5XE=";
          };
          standalone = pkgs.stdenvNoCC.mkDerivation {
            pname = "kmet-extensions-standalone";
            version = "0.6.4";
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
            version = "0.6.4";
            src = kmet;
            nativeBuildInputs = [ babashka ];
            # Keep extension libraries out of the shared ~/.m2. The path must
            # contain ".m2", which kmet uses to recognise downloaded jars.
            # TODO: drop this patch once kmet supports a custom Maven repository:
            # https://github.com/kmetia/kmet-agent/issues/37
            postPatch = ''
              substituteInPlace modules/app/src/kmet/app/extensions/context.cljc \
                --replace-fail ':extra {:deps deps-map' \
                  ':extra {:mvn/local-repo (str (System/getProperty "user.home") "/.kmet/.m2/repository") :deps deps-map'
            '';
            buildPhase = ''
              export HOME="$TMPDIR/home"
              mkdir -p "$HOME"
              # --classpath bypasses bb.edn dependency resolution entirely.
              cp=$(find ${maven} -name '*.jar' -print | paste -sd:)
              libs="${pkgs.lib.concatMapStringsSep ":" (name: "${libs.${name}}/src") libNames}"
              roots=$(bb --config /dev/null -e '(require (quote clojure.edn) (quote clojure.string)) (println (clojure.string/join ":" (:paths (clojure.edn/read-string (slurp "bb.edn")))))')
              bb --config /dev/null --classpath "$roots:$libs:$cp" -e '(require (quote kmet.tasks.build) (quote kmet.app.version)) (with-redefs [kmet.app.version/checkout-version (constantly "v0.6.4")] (kmet.tasks.build/uberjar*))'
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
            # ncurses provides infocmp, which kmet's terminal library runs.
            runtimeInputs = [ babashka pkgs.gitMinimal pkgs.bash pkgs.ripgrep pkgs.ncurses ];
            text = ''
              # The trailing colon keeps the default terminfo locations.
              export TERMINFO_DIRS="''${TERMINFO_DIRS:+$TERMINFO_DIRS:}${pkgs.kitty.terminfo}/share/terminfo:"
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
            env PATH=/nonexistent ./kmet-extensions --version | grep -Fx 'kmet v0.6.4'
            env PATH=/nonexistent ./kmet-extensions --help | grep -F 'Usage: kmet'
            test -z "$(ls -A scratch)"
            touch "$out"
          '';
          smoke = pkgs.runCommand "kmet-extensions-smoke" { } ''
            export HOME="$TMPDIR/home"
            mkdir -p "$HOME"
            ${package}/bin/kmet-extensions --version | grep -Fx 'kmet v0.6.4'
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
          meta.description = "Run pinned kmet on Babashka with all ten extensions";
          program = "${self.packages.${system}.launcher}/bin/kmet-extensions";
        };
      });
    };
}

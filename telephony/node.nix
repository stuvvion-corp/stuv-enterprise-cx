# FreeSWITCH del nodo de voz, con la versión fijada: el mismo contenido en cada compilación, también en ARM64.
let
  nixpkgs = fetchTarball {
    url = "https://releases.nixos.org/nixos/25.11/nixos-25.11.12484.b6018f87da91/nixexprs.tar.xz";
    sha256 = "1m4ivgs9j5wb7yna6ab0lr1vyvkcncn3zvk978amcswadci5lsi1";
  };
in (import nixpkgs { config = { }; overlays = [ ]; }).freeswitch

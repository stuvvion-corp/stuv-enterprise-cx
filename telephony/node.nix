# FreeSWITCH del nodo de voz, con la versión fijada: el mismo contenido en cada compilación, también en ARM64.
# Solo lleva los módulos que carga conf/freeswitch.xml y spandsp, que la compilación exige. mod_avmd (contestadores) no viene en la compilación habitual, así que se compila aquí: tarda unos minutos la primera vez.
let
  nixpkgs = fetchTarball {
    url = "https://releases.nixos.org/nixos/25.11/nixos-25.11.12484.b6018f87da91/nixexprs.tar.xz";
    sha256 = "1m4ivgs9j5wb7yna6ab0lr1vyvkcncn3zvk978amcswadci5lsi1";
  };
in (import nixpkgs { config = { }; overlays = [ ]; }).freeswitch.override {
  modules = m: [
    m.applications.avmd m.applications.commands m.applications.curl m.applications.dptools m.applications.spandsp
    m.codecs.opus m.dialplans.xml m.endpoints.rtc m.endpoints.sofia m.endpoints.verto m.event_handlers.event_socket
    m.formats.native_file m.formats.sndfile m.formats.tone_stream m.languages.lua m.loggers.console
  ];
}

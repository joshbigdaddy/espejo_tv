import { createFileRoute } from "@tanstack/react-router";
import { useState, type ReactNode } from "react";
import { Cast, Download, Gauge, Tv, Wifi } from "lucide-react";

export const Route = createFileRoute("/")({ component: Home });

function Home() {
  const [tab, setTab] = useState<"phone" | "tv">("phone");

  return (
    <main className="mx-auto flex min-h-screen w-full max-w-3xl flex-col px-5 py-8 sm:px-8 sm:py-12">
      <header className="flex items-center justify-between gap-4">
        <div className="flex items-center gap-3">
          <span className="grid h-10 w-10 place-items-center rounded-xl bg-primary text-ink">
            <Tv size={20} strokeWidth={2.2} />
          </span>
          <div>
            <p className="font-display text-lg font-extrabold tracking-tight">Espejo TV</p>
            <p className="text-sm text-muted">Gratis · sin anuncios</p>
          </div>
        </div>
        <a
          href="/espejo-tv.apk"
          download="EspejoTV.apk"
          className="inline-flex min-h-11 items-center gap-2 rounded-xl bg-primary px-4 text-sm font-bold text-ink"
        >
          <Download size={16} />
          APK
        </a>
      </header>

      <section className="mt-10">
        <p className="text-sm font-semibold tracking-widest text-primary">ANDROID 7 O SUPERIOR</p>
        <h1 className="mt-3 font-display text-4xl font-extrabold leading-tight tracking-tight sm:text-5xl">
          Tu pantalla en la tele, sin volver a comprimirla.
        </h1>
        <p className="mt-4 max-w-2xl text-lg leading-relaxed text-muted">
          Espejo TV conecta el móvil a un televisor Miracast o a un Fire TV. La vía principal es el
          codificador de hardware del propio Android: la app no mete la imagen en una segunda cola,
          así que no suma latencia.
        </p>
        <div className="mt-6 flex max-w-xl flex-col items-start gap-3">
          <a
            href="/espejo-tv.apk"
            download="EspejoTV.apk"
            className="inline-flex min-h-12 items-center justify-center gap-2 rounded-2xl bg-primary px-5 text-base font-bold text-ink"
          >
            <Download size={18} />
            Descargar Espejo TV
          </a>
          <p className="text-sm leading-relaxed text-muted">
            Un solo archivo. Se instala en el móvil y, si hace falta, en el Fire TV.
          </p>
        </div>
      </section>

      <section className="mt-10 grid gap-3 sm:grid-cols-3">
        <Info icon={<Cast size={18} />} title="Miracast nativo" text="Misma ruta que Proyectar o Smart View. Hardware, sin recodificar." />
        <Info icon={<Wifi size={18} />} title="Fire TV directo" text="Si la tele no sale en la lista, el mismo APK recibe H.264 a 30 fps." />
        <Info icon={<Gauge size={18} />} title="Nítido, no más lento" text="1080p y unos 14 Mb/s. Sin fotogramas B y sin búfer de reproducción." />
      </section>

      <section className="mt-12">
        <h2 className="font-display text-2xl font-bold">Cómo probarlo</h2>
        <div className="mt-4 grid grid-cols-2 gap-2 rounded-2xl bg-surface p-1">
          <button
            type="button"
            onClick={() => setTab("phone")}
            className={tab === "phone" ? "min-h-11 rounded-xl bg-primary font-bold text-ink" : "min-h-11 rounded-xl font-semibold text-muted"}
          >
            En el móvil
          </button>
          <button
            type="button"
            onClick={() => setTab("tv")}
            className={tab === "tv" ? "min-h-11 rounded-xl bg-primary font-bold text-ink" : "min-h-11 rounded-xl font-semibold text-muted"}
          >
            En el Fire TV
          </button>
        </div>
        {tab === "phone" ? <PhoneSteps /> : <TvSteps />}
      </section>

      <section className="mt-12 rounded-2xl border border-line bg-surface p-5">
        <h2 className="font-display text-2xl font-bold">Calidad sin cola extra</h2>
        <ul className="mt-4 space-y-3 text-sm leading-relaxed text-muted">
          <li>Miracast del sistema no vuelve a codificar: la imagen sale del chip del móvil hacia la tele.</li>
          <li>La transmisión directa, si la usas, va a 30 fps. A 60 fps el texto se ve peor y el codificador no es más rápido.</li>
          <li>Perfil High, bitrate constante, rango de color completo y cero fotogramas B. Cada frame se envía y se pinta al llegar.</li>
          <li>Wi-Fi en modo de baja latencia mientras la app está abierta. Mejor en 5 GHz, con la VPN apagada.</li>
        </ul>
      </section>

      <section className="mt-8 rounded-2xl border border-line p-5">
        <h2 className="font-display text-xl font-bold">Lo que Android no deja hacer</h2>
        <p className="mt-3 text-sm leading-relaxed text-muted">
          El protocolo Miracast está reservado al sistema. En muchos móviles (sobre todo Pixel) una app
          normal no puede negociarlo por su cuenta. Por eso el botón principal abre la proyección del
          sistema: es la conexión de verdad, con la mejor calidad. La transmisión directa cubre Fire TV
          y Android TV cuando instalas este receptor. Samsung, LG, Sony o TCL en modo Screen Mirroring
          se enlazan por el panel del sistema, no hace falta instalar nada en la tele.
        </p>
      </section>
    </main>
  );
}

function Info({ icon, title, text }: { icon: ReactNode; title: string; text: string }) {
  return (
    <article className="rounded-2xl border border-line bg-surface p-4">
      <div className="text-primary">{icon}</div>
      <h3 className="mt-3 font-semibold">{title}</h3>
      <p className="mt-1 text-sm leading-relaxed text-muted">{text}</p>
    </article>
  );
}

function PhoneSteps() {
  const steps = [
    "Descarga el APK y ábrelo. Si Android avisa, permite instalar apps de este origen.",
    "Acepta dispositivos cercanos o ubicación: el sistema lo exige para buscar pantallas. No se guarda.",
    "Pulsa «Abrir proyección del sistema» y elige la tele. Si aparece en la lista de Espejo TV, conéctala desde ahí.",
    "Para comprobar la nitidez, abre la carta de ajuste con el espejo ya activo.",
  ];
  return <Steps items={steps} />;
}

function TvSteps() {
  const steps = [
    "En el Fire TV: Ajustes, Pantalla y sonidos, y activa la duplicación de pantalla. Luego usa Miracast desde el móvil.",
    "Si la tele no aparece: en el Fire TV permite orígenes desconocidos, instala este mismo APK y pulsa «Usar este aparato como televisor».",
    "Anota la IP que muestra la tele. En el móvil, modo Nítido, escribe esa IP y comparte la pantalla.",
    "El móvil pedirá permiso para capturar la pantalla. A partir de ahí la tele muestra el móvil a 1080p.",
  ];
  return <Steps items={steps} />;
}

function Steps({ items }: { items: string[] }) {
  return (
    <ol className="mt-4 space-y-3">
      {items.map((item, index) => (
        <li key={item} className="flex gap-3 rounded-2xl bg-surface-2 px-4 py-3">
          <span className="grid h-7 w-7 shrink-0 place-items-center rounded-full bg-primary text-sm font-bold text-ink">
            {index + 1}
          </span>
          <p className="text-sm leading-relaxed text-fg">{item}</p>
        </li>
      ))}
    </ol>
  );
}

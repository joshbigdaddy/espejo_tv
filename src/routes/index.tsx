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
            Versión 1.2.1. Un archivo .apk. Si el móvil lo guarda como .zip, renómbralo a EspejoTV.apk antes de abrirlo.
          </p>
        </div>
      </section>

      <section className="mt-10 grid gap-3 sm:grid-cols-3">
        <Info icon={<Cast size={18} />} title="Búsqueda Miracast" text="Wi-Fi Direct, el protocolo de Miracast. Google Cast queda en una lista aparte." />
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
          La búsqueda se repite sola mientras la app está abierta. Al conectar, Espejo TV busca la IP
          del televisor en el enlace Wi-Fi Direct y, si hace falta, prueba el puerto Miracast. La
          conexión por IP usa la dirección que muestra el receptor (puedes escribir IP:puerto) y sale
          por la Wi-Fi, no por los datos móviles. Los ajustes de imagen —resolución, Mb/s, fps, clave
          y perfil— son los que usa esa transmisión.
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
    "Acepta dispositivos cercanos. No se guarda tu posición.",
    "Pon la tele en Screen Mirroring o recepción Miracast y pulsa «Buscar televisores Miracast».",
    "Elige la tele de esa lista. Google Cast, si aparece, está en un bloque aparte y no es Miracast.",
    "Los ajustes de búsqueda dejan ver equipos sin marca, repetir el barrido y usar 5 GHz.",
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

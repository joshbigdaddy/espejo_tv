import { r as __toESM } from "../_runtime.mjs";
import { Wt as require_react, y as require_jsx_runtime } from "../_libs/@tanstack/react-router+[...].mjs";
import { a as Download, i as Gauge, n as Tv, o as Cast, t as Wifi } from "../_libs/lucide-react.mjs";
// node_modules/.nitro/vite/services/ssr/assets/routes-C8nBW3wc.js
var import_react = /* @__PURE__ */ __toESM(require_react());
var import_jsx_runtime = require_jsx_runtime();
function Home() {
	const [tab, setTab] = (0, import_react.useState)("phone");
	return /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("main", {
		className: "mx-auto flex min-h-screen w-full max-w-3xl flex-col px-5 py-8 sm:px-8 sm:py-12",
		children: [
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("header", {
				className: "flex items-center justify-between gap-4",
				children: [/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("div", {
					className: "flex items-center gap-3",
					children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("span", {
						className: "grid h-10 w-10 place-items-center rounded-xl bg-primary text-ink",
						children: /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Tv, {
							size: 20,
							strokeWidth: 2.2
						})
					}), /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("div", { children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
						className: "font-display text-lg font-extrabold tracking-tight",
						children: "Espejo TV"
					}), /* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
						className: "text-sm text-muted",
						children: "Gratis · sin anuncios"
					})] })]
				}), /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("a", {
					href: "/espejo-tv.apk",
					download: "EspejoTV.apk",
					className: "inline-flex min-h-11 items-center gap-2 rounded-xl bg-primary px-4 text-sm font-bold text-ink",
					children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)(Download, { size: 16 }), "APK"]
				})]
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("section", {
				className: "mt-10",
				children: [
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
						className: "text-sm font-semibold tracking-widest text-primary",
						children: "ANDROID 7 O SUPERIOR"
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)("h1", {
						className: "mt-3 font-display text-4xl font-extrabold leading-tight tracking-tight sm:text-5xl",
						children: "Tu pantalla en la tele, sin volver a comprimirla."
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
						className: "mt-4 max-w-2xl text-lg leading-relaxed text-muted",
						children: "Espejo TV conecta el móvil a un televisor Miracast o a un Fire TV. La vía principal es el codificador de hardware del propio Android: la app no mete la imagen en una segunda cola, así que no suma latencia."
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("div", {
						className: "mt-6 flex max-w-xl flex-col items-start gap-3",
						children: [/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("a", {
							href: "/espejo-tv.apk",
							download: "EspejoTV.apk",
							className: "inline-flex min-h-12 items-center justify-center gap-2 rounded-2xl bg-primary px-5 text-base font-bold text-ink",
							children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)(Download, { size: 18 }), "Descargar Espejo TV"]
						}), /* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
							className: "text-sm leading-relaxed text-muted",
							children: "Un archivo .apk. Si el móvil lo guarda como .zip, renómbralo a EspejoTV.apk antes de abrirlo."
						})]
					})
				]
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("section", {
				className: "mt-10 grid gap-3 sm:grid-cols-3",
				children: [
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)(Info, {
						icon: /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Cast, { size: 18 }),
						title: "Búsqueda Miracast",
						text: "Wi-Fi Direct, el protocolo de Miracast. Google Cast queda en una lista aparte."
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)(Info, {
						icon: /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Wifi, { size: 18 }),
						title: "Fire TV directo",
						text: "Si la tele no sale en la lista, el mismo APK recibe H.264 a 30 fps."
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)(Info, {
						icon: /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Gauge, { size: 18 }),
						title: "Nítido, no más lento",
						text: "1080p y unos 14 Mb/s. Sin fotogramas B y sin búfer de reproducción."
					})
				]
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("section", {
				className: "mt-12",
				children: [
					/* @__PURE__ */ (0, import_jsx_runtime.jsx)("h2", {
						className: "font-display text-2xl font-bold",
						children: "Cómo probarlo"
					}),
					/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("div", {
						className: "mt-4 grid grid-cols-2 gap-2 rounded-2xl bg-surface p-1",
						children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("button", {
							type: "button",
							onClick: () => setTab("phone"),
							className: tab === "phone" ? "min-h-11 rounded-xl bg-primary font-bold text-ink" : "min-h-11 rounded-xl font-semibold text-muted",
							children: "En el móvil"
						}), /* @__PURE__ */ (0, import_jsx_runtime.jsx)("button", {
							type: "button",
							onClick: () => setTab("tv"),
							className: tab === "tv" ? "min-h-11 rounded-xl bg-primary font-bold text-ink" : "min-h-11 rounded-xl font-semibold text-muted",
							children: "En el Fire TV"
						})]
					}),
					tab === "phone" ? /* @__PURE__ */ (0, import_jsx_runtime.jsx)(PhoneSteps, {}) : /* @__PURE__ */ (0, import_jsx_runtime.jsx)(TvSteps, {})
				]
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("section", {
				className: "mt-12 rounded-2xl border border-line bg-surface p-5",
				children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("h2", {
					className: "font-display text-2xl font-bold",
					children: "Calidad sin cola extra"
				}), /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("ul", {
					className: "mt-4 space-y-3 text-sm leading-relaxed text-muted",
					children: [
						/* @__PURE__ */ (0, import_jsx_runtime.jsx)("li", { children: "Miracast del sistema no vuelve a codificar: la imagen sale del chip del móvil hacia la tele." }),
						/* @__PURE__ */ (0, import_jsx_runtime.jsx)("li", { children: "La transmisión directa, si la usas, va a 30 fps. A 60 fps el texto se ve peor y el codificador no es más rápido." }),
						/* @__PURE__ */ (0, import_jsx_runtime.jsx)("li", { children: "Perfil High, bitrate constante, rango de color completo y cero fotogramas B. Cada frame se envía y se pinta al llegar." }),
						/* @__PURE__ */ (0, import_jsx_runtime.jsx)("li", { children: "Wi-Fi en modo de baja latencia mientras la app está abierta. Mejor en 5 GHz, con la VPN apagada." })
					]
				})]
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsxs)("section", {
				className: "mt-8 rounded-2xl border border-line p-5",
				children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("h2", {
					className: "font-display text-xl font-bold",
					children: "Lo que Android no deja hacer"
				}), /* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
					className: "mt-3 text-sm leading-relaxed text-muted",
					children: "El protocolo Miracast se busca por Wi-Fi Direct, no por la lista de Google Cast. En un Pixel el sistema no inicia la sesión de vídeo Miracast: la app igual encuentra la tele y pide el enlace. Si el fabricante bloquea la imagen, la transmisión directa cubre un Fire TV o Android TV con esta app instalada. Samsung, LG, Sony o TCL en Screen Mirroring pueden aceptar la sesión del sistema cuando Android la permite."
				})]
			})
		]
	});
}
function Info({ icon, title, text }) {
	return /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("article", {
		className: "rounded-2xl border border-line bg-surface p-4",
		children: [
			/* @__PURE__ */ (0, import_jsx_runtime.jsx)("div", {
				className: "text-primary",
				children: icon
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsx)("h3", {
				className: "mt-3 font-semibold",
				children: title
			}),
			/* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
				className: "mt-1 text-sm leading-relaxed text-muted",
				children: text
			})
		]
	});
}
function PhoneSteps() {
	return /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Steps, { items: [
		"Descarga el APK y ábrelo. Si Android avisa, permite instalar apps de este origen.",
		"Acepta dispositivos cercanos. No se guarda tu posición.",
		"Pon la tele en Screen Mirroring o recepción Miracast y pulsa «Buscar televisores Miracast».",
		"Elige la tele de esa lista. Google Cast, si aparece, está en un bloque aparte y no es Miracast.",
		"Los ajustes de búsqueda dejan ver equipos sin marca, repetir el barrido y usar 5 GHz."
	] });
}
function TvSteps() {
	return /* @__PURE__ */ (0, import_jsx_runtime.jsx)(Steps, { items: [
		"En el Fire TV: Ajustes, Pantalla y sonidos, y activa la duplicación de pantalla. Luego usa Miracast desde el móvil.",
		"Si la tele no aparece: en el Fire TV permite orígenes desconocidos, instala este mismo APK y pulsa «Usar este aparato como televisor».",
		"Anota la IP que muestra la tele. En el móvil, modo Nítido, escribe esa IP y comparte la pantalla.",
		"El móvil pedirá permiso para capturar la pantalla. A partir de ahí la tele muestra el móvil a 1080p."
	] });
}
function Steps({ items }) {
	return /* @__PURE__ */ (0, import_jsx_runtime.jsx)("ol", {
		className: "mt-4 space-y-3",
		children: items.map((item, index) => /* @__PURE__ */ (0, import_jsx_runtime.jsxs)("li", {
			className: "flex gap-3 rounded-2xl bg-surface-2 px-4 py-3",
			children: [/* @__PURE__ */ (0, import_jsx_runtime.jsx)("span", {
				className: "grid h-7 w-7 shrink-0 place-items-center rounded-full bg-primary text-sm font-bold text-ink",
				children: index + 1
			}), /* @__PURE__ */ (0, import_jsx_runtime.jsx)("p", {
				className: "text-sm leading-relaxed text-fg",
				children: item
			})]
		}, item))
	});
}
export { Home as component };

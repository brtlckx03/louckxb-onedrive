package net.lckx.garmin;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static net.lckx.garmin.DescribeGarminFile.esc;

/**
 * What every page shares: the menu with all pages, the account switch, the English/Dutch switch and the light/dark theme.
 * <p>Usage in a page generator:
 * <ul>
 *   <li>put {@link #HEAD} inside {@code <head>}, before the page's own scripts: it defines {@code LANG} ('en' or 'nl'),
 *       {@code L(en, nl)} for text built in JavaScript, and fills in every element with a {@code data-nl} attribute
 *       (its Dutch inner HTML) once the page has loaded; {@code data-nl-title}, {@code data-nl-aria} and
 *       {@code data-nl-placeholder} do the same for those attributes. Call {@code applyLang(el)} after inserting HTML
 *       that has {@code data-nl} attributes;</li>
 *   <li>put {@code Site.nav(PAGE_FILE, 0)} where the page's menu goes (depth = folders below the account folder,
 *       2 for the day reports in YYYY/MM/).</li>
 * </ul>
 * English is the default; the choice is kept in localStorage ("garmin-lang"), so it holds for every page, and
 * {@code ?lang=nl} in the address sets it too.
 */
final class Site {
    private Site() {}

    /** The menu groups: [English, Dutch] and their pages [file, English, Dutch]; the together pages join the maps. */
    private record Group(String en, String nl, List<String[]> pages) {}

    private static List<Group> groups() {
        List<String[]> maps = new ArrayList<>(List.of(
                new String[]{Heatmap.PAGE_FILE, "Heatmap", "Heatmap"},
                new String[]{Explorer.PAGE_FILE, "Explorer", "Verkenner"},
                new String[]{YearsInMotion.PAGE_FILE, "Years in motion", "Jaren in beweging"}));
        for (String p : Together.partners()) {
            String label = DescribeGarminFile.accountLabelOf(p);
            maps.add(new String[]{Together.pageFile(p), "With " + label, "Met " + label});
        }
        return List.of(
                new Group(null, null, List.<String[]>of(new String[]{"index.html", "Overview", "Overzicht"})),
                new Group("Maps", "Kaarten", maps),
                new Group("Performance", "Prestaties", List.of(
                        new String[]{Records.PAGE_FILE, "Records", "Records"},
                        new String[]{BestEfforts.PAGE_FILE, "Best efforts", "Beste prestaties"},
                        new String[]{Segments.PAGE_FILE, "Segments", "Segmenten"},
                        new String[]{Fitness.PAGE_FILE, "Fitness", "Conditie"})),
                new Group(null, null, List.<String[]>of(new String[]{YearReview.PAGE_FILE, "Year in review", "Jaaroverzicht"})));
    }

    /** This account's pages: [file, English, Dutch]. */
    private static List<String[]> pages() {
        List<String[]> pages = new ArrayList<>();
        for (Group g : groups()) pages.addAll(g.pages());
        return pages;
    }

    /**
     * {@code {"heatmap":["Heatmap","Heatmap"],…}}: the pages other than the overview by file name without ".html",
     * so a day report can offer the way back to the page it was opened from.
     */
    static String pagesJs() {
        StringBuilder b = new StringBuilder("{");
        for (String[] p : pages()) {
            if (p[0].equals("index.html")) continue;
            if (b.length() > 1) b.append(',');
            b.append('"').append(p[0].replaceFirst("\\.html$", "")).append("\":[\"").append(p[1]).append("\",\"").append(p[2]).append("\"]");
        }
        return b.append('}').toString();
    }

    /** The menu: every page of this account, the accounts, and the language. */
    static String nav(String current, int depth) {
        String up = "../".repeat(depth), me = DescribeGarminFile.account();
        StringBuilder h = new StringBuilder("<nav class=\"site-nav\" aria-label=\"Pages\" data-nl-aria=\"Pagina's\"><div class=\"site-pages\">");
        // Wide screens: Overview · Maps ▾ · Performance ▾ · Year in review. A group shows the current page's name.
        StringBuilder all = new StringBuilder();
        String here = null, hereNl = null;
        for (Group g : groups()) {
            if (g.en() == null) {
                for (String[] p : g.pages()) h.append(link(up, p, current));
            } else {
                String[] on = g.pages().stream().filter(p -> p[0].equals(current)).findFirst().orElse(null);
                h.append("<details class=\"site-grp\"><summary").append(on != null ? " class=\"on\"" : "").append(" data-nl=\"")
                        .append(esc(on != null ? on[2] : g.nl())).append("\">").append(esc(on != null ? on[1] : g.en()))
                        .append("</summary><div class=\"site-menu\">");
                for (String[] p : g.pages()) h.append(link(up, p, current));
                h.append("</div></details>");
            }
            if (g.en() != null) all.append("<b data-nl=\"").append(esc(g.nl())).append("\">").append(esc(g.en())).append("</b>");
            for (String[] p : g.pages()) {
                all.append(link(up, p, current));
                if (p[0].equals(current)) {
                    here = p[1];
                    hereNl = p[2];
                }
            }
        }
        // Narrow screens: one button with the current page's name, opening every page.
        if (here == null) {
            here = "Menu";
            hereNl = "Menu";
        }
        h.append("</div><details class=\"site-all\"><summary aria-label=\"Menu\"><span class=\"site-burger\" aria-hidden=\"true\"></span><span data-nl=\"")
                .append(esc(hereNl)).append("\">").append(esc(here)).append("</span></summary><div class=\"site-menu\">").append(all).append("</div></details>");
        h.append("<div class=\"site-switch\">");
        // The same page for the other account; a day report goes to that account's overview.
        List<String> accounts = new ArrayList<>();
        accounts.add(me);
        for (String p : Together.partners()) if (Files.isDirectory(DescribeGarminFile.dataDir(p))) accounts.add(p);
        accounts.sort(String::compareTo);
        if (accounts.size() > 1) {
            h.append("<span class=\"site-seg\" role=\"group\" aria-label=\"Account\">");
            for (String a : accounts) {
                String target;
                if (a.equals(me)) target = depth == 0 ? current : "";
                else if (depth > 0) target = "index.html";
                else if (current.startsWith("together-")) target = Together.pageFile(me);
                else target = current;
                if (a.equals(me)) {
                    h.append("<a aria-current=\"true\">").append(esc(DescribeGarminFile.accountLabelOf(a))).append("</a>");
                } else {
                    String dir = DescribeGarminFile.dataDir(a).getFileName().toString();
                    h.append("<a href=\"").append(up).append("../").append(dir).append('/').append(target).append("\">")
                            .append(esc(DescribeGarminFile.accountLabelOf(a))).append("</a>");
                }
            }
            h.append("</span>");
        }
        h.append("<span class=\"site-seg\" role=\"group\" aria-label=\"Language\" data-nl-aria=\"Taal\">")
                .append("<a href=\"#\" data-lang=\"en\" onclick=\"setLang('en');return false\">EN</a>")
                .append("<a href=\"#\" data-lang=\"nl\" onclick=\"setLang('nl');return false\">NL</a></span>")
                .append("<button type=\"button\" class=\"site-theme\" onclick=\"setTheme()\"></button></div></nav>")
                // Moved to the top right away, not only when the whole page (heatmap data, a long report) has loaded.
                .append("<script>(function(n){if(n&&document.body&&n.parentNode!==document.body)document.body.insertBefore(n,document.body.firstChild)})")
                .append("(document.currentScript&&document.currentScript.previousElementSibling)</script>");
        return h.toString();
    }

    private static String link(String up, String[] p, String current) {
        return "<a href=\"" + up + p[0] + "\"" + (p[0].equals(current) ? " aria-current=\"page\"" : "") + " data-nl=\"" + esc(p[2]) + "\">"
                + esc(p[1]) + "</a>";
    }

    /**
     * Style for the menu, the same dark bar on every page and in both themes. It also holds the light colours of the
     * dark pages (--night, --moon, …): with {@code data-theme="light"} on {@code <html>} those pages turn light.
     */
    private static final String CSS = """
            :root{--site-h:44px;--night-rgb:10,18,32;--deep-rgb:15,26,46;--moon-rgb:238,241,247;--fog-rgb:169,180,202}
            :root[data-theme=light]{--night:#f2f2ee;--deep:#fbfbf8;--rule:#d8dad9;--fog:#3a4354;--moon:#1d2433;--dim:#5f6878;--rest:#e2e4e0;
              --hover:#eceeea;--sel:#e1e5ee;--night-rgb:242,242,238;--deep-rgb:251,251,248;--moon-rgb:29,36,51;--fog-rgb:58,67,84;color-scheme:light}
            :root[data-theme=dark]{color-scheme:dark}
            html{scroll-padding-top:calc(var(--site-h) + 10px)}
            body{padding-top:var(--site-h)!important}
            /* One bar, fixed at the top, identical on every page: it is moved to the start of <body> by the script. */
            body>nav.site-nav{position:fixed!important;top:0!important;left:0!important;right:0!important;height:var(--site-h)!important;
              margin:0!important;padding:0 clamp(8px,2vw,24px)!important;border:0!important;box-sizing:border-box;z-index:10000!important;
              display:flex!important;flex-wrap:nowrap!important;align-items:center!important;justify-content:space-between!important;gap:10px!important;
              background:rgba(10,18,32,.97)!important;color:#dfe5f0!important;box-shadow:0 1px 0 rgba(255,255,255,.08),0 4px 14px rgba(0,0,0,.18);
              font:14px/1.2 system-ui,-apple-system,"Segoe UI",sans-serif!important;letter-spacing:0!important;transform:none!important}
            body>nav.site-nav .site-pages{display:flex;flex-wrap:nowrap!important;align-items:center;gap:2px;min-width:0;flex:1 1 auto}
            body>nav.site-nav .site-switch{display:flex;flex:none;align-items:center;gap:6px;margin:0!important}
            body>nav.site-nav a,body>nav.site-nav summary,body>nav.site-nav button{color:inherit!important;text-decoration:none;padding:5px 10px!important;
              border-radius:999px;opacity:.8;white-space:nowrap;font:inherit!important;cursor:pointer;background:none;border:0;margin:0}
            body>nav.site-nav summary{list-style:none;display:flex;align-items:center;gap:6px;user-select:none}
            body>nav.site-nav summary::-webkit-details-marker{display:none}
            body>nav.site-nav .site-grp summary::after{content:"";width:6px;height:6px;border:solid currentColor;border-width:0 1.5px 1.5px 0;
              transform:translateY(-2px) rotate(45deg);opacity:.7}
            body>nav.site-nav details[open]>summary::after{transform:translateY(1px) rotate(225deg)}
            body>nav.site-nav a:hover,body>nav.site-nav summary:hover,body>nav.site-nav button:hover{opacity:1;background:rgba(255,255,255,.1)}
            body>nav.site-nav a[aria-current],body>nav.site-nav summary.on{opacity:1;background:rgba(255,255,255,.18)!important;color:#fff!important;font-weight:600!important}
            body>nav.site-nav details{position:relative;border:0!important;padding:0!important;margin:0!important;background:none!important}
            body>nav.site-nav .site-menu{position:absolute;top:calc(100% + 8px);left:0;min-width:190px;display:flex;flex-direction:column;gap:2px;
              padding:6px;border-radius:12px;background:#0d1626!important;opacity:1!important;box-shadow:0 0 0 1px rgba(255,255,255,.1),0 14px 36px rgba(0,0,0,.4)}
            body>nav.site-nav .site-menu a{border-radius:8px;padding:8px 12px!important}
            body>nav.site-nav .site-menu b{font-weight:600;font-size:12px;opacity:.55;padding:10px 12px 2px}
            body>nav.site-nav .site-all{display:none}
            body>nav.site-nav .site-burger{width:14px;height:10px;border:solid currentColor;border-width:1.5px 0;position:relative;flex:none}
            body>nav.site-nav .site-burger::after{content:"";position:absolute;left:0;right:0;top:50%;border-top:1.5px solid currentColor;transform:translateY(-50%)}
            body>nav.site-nav .site-seg{display:inline-flex;border:1px solid rgba(255,255,255,.28);border-radius:999px;padding:1px}
            body>nav.site-nav .site-seg a{padding:3px 9px!important}
            body>nav.site-nav .site-theme{width:30px;height:30px;padding:0!important;display:grid;place-items:center;font-size:16px!important}
            body>nav.site-nav a:focus-visible,body>nav.site-nav summary:focus-visible,body>nav.site-nav button:focus-visible{outline:2px solid #fff;outline-offset:1px;opacity:1}
            /* phones: one menu button with the page's name */
            @media (max-width:760px){
              body>nav.site-nav .site-pages{display:none}
              body>nav.site-nav .site-all{display:block;min-width:0;flex:1 1 auto}
              body>nav.site-nav .site-all>summary{opacity:1;font-weight:600;overflow:hidden}
              body>nav.site-nav .site-all>summary span:last-child{overflow:hidden;text-overflow:ellipsis}
              body>nav.site-nav .site-all .site-menu{position:fixed;top:calc(var(--site-h) + 6px);left:8px;right:8px;max-height:calc(100vh - var(--site-h) - 20px);overflow:auto}
              body>nav.site-nav .site-seg a{padding:3px 7px!important}
            }
            @media print{body>nav.site-nav{display:none!important}body{padding-top:0!important}}
            /* before the script has moved it (or without JavaScript) */
            nav.site-nav{display:flex;flex-wrap:wrap;gap:6px;font:14px/1.3 system-ui,sans-serif}
            nav.site-nav a{color:inherit;padding:4px 8px}
            nav.site-nav .site-all{display:none}
            """;

    private static final String SCRIPT = """
            (function(){
              // Light or dark, for every page: the choice in localStorage ("garmin-theme"), else the system's.
              var th=null;try{th=localStorage.getItem('garmin-theme')}catch(e){}
              var mq=window.matchMedia&&matchMedia('(prefers-color-scheme: dark)');
              var theme=window.THEME=th=='dark'||th=='light'?th:mq&&mq.matches?'dark':'light';
              document.documentElement.setAttribute('data-theme',theme);
              // The colours of the dark pages for their scripts (canvas and SVG can't use CSS variables), per theme.
              window.TC=theme=='dark'
                ?{night:'#0a1220',deep:'#0f1a2e',rule:'#1d2a44',fog:'#a9b4ca',moon:'#eef1f7',dim:'#76829b',rest:'#1a2640',
                  rule2:'#16213a',mute:'#4a5878',mute2:'#8f9bb8',nightRgb:'10,18,32',deepRgb:'15,26,46',moonRgb:'238,241,247',fogRgb:'169,180,202'}
                :{night:'#f2f2ee',deep:'#fbfbf8',rule:'#d8dad9',fog:'#3a4354',moon:'#1d2433',dim:'#5f6878',rest:'#e2e4e0',
                  rule2:'#e6e7e4',mute:'#a3acbd',mute2:'#6b7487',nightRgb:'242,242,238',deepRgb:'251,251,248',moonRgb:'29,36,51',fogRgb:'58,67,84'};
              window.setTheme=function(x){x=x||(theme=='dark'?'light':'dark');try{localStorage.setItem('garmin-theme',x)}catch(e){}location.reload()};
              if(!th&&mq&&mq.addEventListener)mq.addEventListener('change',function(){location.reload()});
              var m=/[?&]lang=(en|nl)/.exec(location.search),l=null;
              try{l=m?m[1]:localStorage.getItem('garmin-lang');if(m)localStorage.setItem('garmin-lang',m[1])}catch(e){}
              var lang=window.LANG=l=='nl'?'nl':'en';document.documentElement.lang=lang;
              // L(en, nl) translates. Leaflet also claims the global L: whenever it sets it (on load, or in noConflict),
              // its namespace is copied onto the translator, so L('…','…') and L.map(…) both keep working.
              var T=function(en,nl){return lang=='nl'&&nl!=null?nl:en};
              if(window.L&&window.L.map)Object.assign(T,window.L);
              try{Object.defineProperty(window,'L',{configurable:true,get:function(){return T},
                set:function(v){if(v&&v!==T&&typeof v=='object')Object.assign(T,v)}})}catch(e){window.L=T}
              // Shared by the page scripts: HTML-escape a value, and a whole number with thin spaces (12 345).
              window.esc=function(s){return String(s).replace(/[&<>"]/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]})};
              window.fmtInt=function(v){return Math.round(v).toLocaleString('en-US').replace(/,/g,' ')};
              window.setLang=function(x){try{localStorage.setItem('garmin-lang',x)}catch(e){}
                if(/[?&]lang=/.test(location.search))location.search='';else location.reload()};
              window.applyLang=function(root){root=root||document;
                root.querySelectorAll('.site-nav .site-theme').forEach(function(b){b.textContent=theme=='dark'?'\\u2600\\uFE0E':'\\u263E\\uFE0E';
                  b.title=b.ariaLabel=theme=='dark'?T('Light theme','Licht thema'):T('Dark theme','Donker thema')});
                root.querySelectorAll('.site-nav [data-lang]').forEach(function(a){if(a.dataset.lang==lang)a.setAttribute('aria-current','true');else a.removeAttribute('aria-current')});
                if(lang!='nl')return;
                root.querySelectorAll('[data-nl]').forEach(function(e){e.innerHTML=e.getAttribute('data-nl')});
                [['data-nl-title','title'],['data-nl-aria','aria-label'],['data-nl-placeholder','placeholder']].forEach(function(p){
                  root.querySelectorAll('['+p[0]+']').forEach(function(e){e.setAttribute(p[1],e.getAttribute(p[0]))})});
              };
              // The menu always sits in the same place: first in <body>, as the fixed bar; the current page scrolled into view.
              function bar(){var n=document.querySelector('nav.site-nav');if(n&&n.parentNode!==document.body)document.body.insertBefore(n,document.body.firstChild);}
              // One menu open at a time; a click elsewhere or Escape closes it.
              document.addEventListener('click',function(e){document.querySelectorAll('.site-nav details[open]').forEach(function(d){if(!d.contains(e.target))d.open=false})});
              document.addEventListener('keydown',function(e){if(e.key=='Escape')document.querySelectorAll('.site-nav details[open]').forEach(function(d){d.open=false})});
              function ready(){bar();applyLang()}
              if(document.readyState=='loading')document.addEventListener('DOMContentLoaded',ready);else ready();
            })();
            """;

    /** Goes in {@code <head>} before the page's own scripts. */
    static final String HEAD = "<style>" + CSS + "</style><script>" + SCRIPT + "</script>";
}

const glyphs={
 palette:'M12 2a10 10 0 1 0 0 20c4 0 1-4 3-6s7 1 7-5c0-5-5-9-10-9ZM7 13h.1M9 8h.1M14 6.5h.1M18 10h.1',
 history:'M3 5v5h5M3 10a9 9 0 1 1 1 7M12 7v5l4 2',
 warn:'M12 3 2 21H22ZM12 9v5m0 3v.2',
 inbox:'M2 13 6 4h12l4 9v7H2ZM2 13h6l2 3h4l2-3h6',
 send:'M3 10 21 3 14 21 11 13 3 10ZM11 13 21 3',
 devices:'M12 16H4Q2 16 2 14V6Q2 4 4 4H17Q19 4 19 6V7M6 20H12M9 16V20M15 11Q15 9 17 9H20Q22 9 22 11V20Q22 22 20 22H17Q15 22 15 20ZM18 19H19',
 tasks:'M4 6H5M9 6H21M4 12H5M9 12H21M4 18H5M9 18H21',
 shield:'M12 2 21 6V11C21 16 17 20 12 22 7 20 3 16 3 11V6ZM8 12 11 15 16 9',
 down:'M12 3V15M7 10 12 15 17 10M4 15V19Q4 21 6 21H18Q20 21 20 19V15',
 plus:'M12 4V20M4 12H20',right:'M9 5 16 12 9 19',
 close:'M5 5 19 19M5 19 19 5',check:'M5 12 10 17 20 6',
 done:'M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12M7.5 12 11 15.5 17 9',
 folder:'M3 7V6Q3 4 5 4H9L12 7H19Q21 7 21 9V18Q21 20 19 20H5Q3 20 3 18ZM3 10H21',
 moon:'M20.5 14A9 9 0 0 1 10 3.5 9 9 0 1 0 20.5 14Z',
 sun:'M17 12A5 5 0 1 1 7 12A5 5 0 1 1 17 12M12 1V3M12 21V23M1 12H3M21 12H23M4 4 5 5M19 19 20 20M4 20 5 19M19 5 20 4',
 pc:'M4 4H20Q22 4 22 6V15Q22 17 20 17H4Q2 17 2 15V6Q2 4 4 4ZM8 21H16M12 17V21',
 mobile:'M8 2H16Q19 2 19 5V19Q19 22 16 22H8Q5 22 5 19V5Q5 2 8 2ZM10 19H14',
 fold:'M4 3H20Q22 3 22 5V19Q22 21 20 21H4Q2 21 2 19V5Q2 3 4 3ZM12 3V21',
 wifi:'M2 8Q12 0 22 8M5 12Q12 6 19 12M8 16Q12 12 16 16M11.6 20H12.4',
 scan:'M3 8V5Q3 3 5 3H8M16 3H19Q21 3 21 5V8M3 16V19Q3 21 5 21H8M16 21H19Q21 21 21 19V16M6 12H18',
 doc:'M6 2H14L20 8V20Q20 22 18 22H6Q4 22 4 20V4Q4 2 6 2ZM14 2V8H20M8 13H16M8 17H13',
 play:'M4 5H20Q22 5 22 7V17Q22 19 20 19H4Q2 19 2 17V7Q2 5 4 5ZM10 9V15L15 12Z',
 adjust:'M3 7H8M12 7H21M3 17H13M17 17H21M12 7A2 2 0 1 0 8 7A2 2 0 1 0 12 7M17 17A2 2 0 1 0 13 17A2 2 0 1 0 17 17'
}
function ico(id,s=19){return '<svg class="ico" aria-hidden="true" width="'+s+'" height="'+s+'" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round"><path d="'+glyphs[id]+'"/></svg>'}
function bird(s){return '<svg width="'+s+'" height="'+s+'" viewBox="0 0 512 512" aria-hidden="true"><use href="#swallow"/></svg>'}
let serial=0
function device(name){
 const kind=/fold|折叠/i.test(name)?'fold':/tab|pad|平板/i.test(name)?'tab':/电脑|windows|PC|desktop|asus|laptop|book/i.test(name)?'pc':'mobile'
 const [a,b,c]={fold:['#023b40','#60e5c8','#068289'],tab:['#2a2168','#f1a2fa','#8767e7'],pc:['#09266e','#99cfff','#275ff0'],mobile:['#621c3f','#ffd374','#f7663e']}[kind],k='d'+(++serial)
 const [x,y,w,h,r]={mobile:[37,4,36,73,6],fold:[22,5,66,71,6],tab:[8,10,94,61,6],pc:[10,7,90,61,4]}[kind]
 return `<svg class="hardware" viewBox="0 0 110 84" aria-hidden="true"><defs>
 <linearGradient id="${k}a" x2=".92" y2="1"><stop stop-color="${a}"/><stop offset=".41" stop-color="${c}"/><stop offset=".69" stop-color="${b}"/><stop offset="1" stop-color="${a}"/></linearGradient>
 <linearGradient id="${k}b" x2=".9" y2=".48"><stop stop-color="${b}"/><stop offset=".4" stop-color="${c}"/><stop offset="1" stop-color="${a}"/></linearGradient>
 <linearGradient id="${k}m"><stop stop-color="#505764"/><stop offset=".55" stop-color="#edeef0"/><stop offset="1" stop-color="#737c85"/></linearGradient>
 <clipPath id="${k}c"><rect x="${x+2.6}" y="${y+2.6}" width="${w-5.2}" height="${h-5.2}" rx="${r-2}"/></clipPath></defs>
 <rect x="${x}" y="${y}" width="${w}" height="${h}" rx="${r}" fill="#12171d" stroke="url(#${k}m)" stroke-width="2"/>
 <g clip-path="url(#${k}c)"><svg x="${x}" y="${y}" width="${w}" height="${h}" viewBox="0 0 100 100" preserveAspectRatio="none">
 <rect width="100" height="100" fill="url(#${k}a)"/>
 <path d="M-10 63C33 77 27 -13 110 1Q77 4 66 46T-10 95" fill="url(#${k}b)"/>
 <path d="M-5 109Q4 70 52 66T99 1L117 111" fill="url(#${k}b)"/>
 <path d="M0 106Q33 72 64 74T106 40V100" fill="url(#${k}a)"/>
 <path d="M-10 63C33 77 27 -13 110 1M-5 109Q4 70 52 66T99 1" stroke="white" opacity=".48" fill="none" stroke-width=".82"/>
 </svg></g>
 ${kind==='fold'?'<path d="M55 8V73" stroke="#0c252944" stroke-width="2"/><path d="M56 8V73" stroke="#ffffff66"/>':''}
 ${kind==='pc'?'<path d="M2 67H108L105 72H5Z" fill="url(#'+k+'m)" stroke="#868891"/><path d="M45 68H65" stroke="#484b50" stroke-width="2"/>':''}
 ${['mobile','fold'].includes(kind)?'<circle cx="'+(kind==='fold'?79:55)+'" cy="'+(y+5.5)+'" r="1.6" fill="#17171b"/>':''}
 </svg>`
}
const folder=`<svg class="art" viewBox="0 0 164 115" aria-hidden="true">
<defs><linearGradient id="folder" x1=".3" y1="0" x2=".6" y2="1"><stop stop-color="#ff9941"/><stop offset="1" stop-color="#fa440d"/></linearGradient><linearGradient id="top" x2=".7" y2="1"><stop stop-color="#ff7c23"/><stop offset="1" stop-color="#f0340a"/></linearGradient><radialGradient id="air"><stop stop-color="#e94609" stop-opacity=".25"/><stop offset="1" stop-color="#f27320" stop-opacity="0"/></radialGradient></defs>
<ellipse cx="81" cy="100" rx="65" ry="11" fill="url(#air)"/>
<path d="M11 60C-8 37 42 48 35 25S-1 43 57 35Q102 27 128 12" fill="none" stroke="#f58648" stroke-dasharray="3 5" stroke-linecap="round" stroke-width="1.6"/>
<g transform="rotate(-6 80 61)">
<path d="M30 42Q30 34 37 34H60L73 45H118Q126 45 126 53V87Q126 98 116 98H40Q30 98 30 88Z" fill="url(#top)"/>
<g transform="rotate(14 96 59)"><rect x="61" y="22" width="58" height="63" rx="6" fill="#fff" stroke="#ffd5bf" stroke-width="1.5"/><path d="M70 35H104M70 43H94M70 51H109" stroke="#ffd7bc" stroke-linecap="round" stroke-width="4"/></g>
<path d="M31 60Q29 53 37 53H127Q135 53 133 61L127 89Q126 98 116 98H39Q31 98 31 89Z" fill="url(#folder)"/>
<path d="M36 54H127" stroke="#ffd898" stroke-width="2"/><use href="#swallow" x="66" y="62" width="29" height="29" style="filter:brightness(0) invert(1);opacity:.94"/></g>
<path d="M114 11 152 4 133 32 129 19Z" fill="#ff6a23"/><path d="M129 19 152 4 125 17" fill="#ffe7c2"/><path d="M129 19 127 26 132 23" fill="#c04a21"/>
</svg>`

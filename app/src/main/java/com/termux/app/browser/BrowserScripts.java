package com.termux.app.browser;

import com.google.gson.Gson;

/** JavaScript the browser tool runs in the page. Each returns a JSON value. */
final class BrowserScripts {

    private static final Gson GSON = new Gson();

    private BrowserScripts() {
    }

    static String quote(String s) {
        return GSON.toJson(s == null ? "" : s);
    }

    /**
     * Helpers shared by the scripts below. Elements numbered by the snapshot can be in the page,
     * in open shadow roots, or in same-origin iframes: {@code F(ref)} finds one and returns it
     * with the offset of its frame; {@code A()} is the focused element, through shadow roots and
     * frames; {@code W(a, b)} is whether b is inside a, across shadow boundaries.
     */
    private static final String HELPERS =
            "function F(ref){var sel='[data-agent-ref=\"'+ref+'\"]';"
                    + "function s(root,ox,oy){var e=root.querySelector(sel);if(e)return {e:e,ox:ox,oy:oy};"
                    + "var all=root.querySelectorAll('*');for(var i=0;i<all.length;i++){var n=all[i];"
                    + "if(n.shadowRoot){var r=s(n.shadowRoot,ox,oy);if(r)return r;}"
                    + "if(n.tagName=='IFRAME'||n.tagName=='FRAME'){try{var d=n.contentDocument;if(d){var b=n.getBoundingClientRect();"
                    + "var r2=s(d,ox+b.left+n.clientLeft,oy+b.top+n.clientTop);if(r2)return r2;}}catch(x){}}}return null;}"
                    + "return s(document,0,0);}"
                    + "function A(){var a=document.activeElement;while(a){if(a.shadowRoot&&a.shadowRoot.activeElement)a=a.shadowRoot.activeElement;"
                    + "else if(a.tagName=='IFRAME'){try{var d=a.contentDocument;if(d&&d.activeElement&&d.activeElement!==d.body)a=d.activeElement;else break;}catch(x){break;}}"
                    + "else break;}return a;}"
                    + "function W(a,b){while(b){if(b===a)return true;b=b.parentNode||b.host;}return false;}";

    /**
     * The page as text in reading order: headings as "#", text, and every element that can be
     * used as a numbered line ("[3] button "Save"") whose number the other actions take. It reads
     * open shadow roots (with their slots) and same-origin iframes; other iframes are listed.
     * Numbers are stored on the elements (data-agent-ref) until the next snapshot.
     */
    static String snapshot(int maxChars) {
        return "(function(){" + HELPERS + "var MAX=" + maxChars + ",out=[],n=0,len=0,buf='',cut=false;"
                + "function clear(root){root.querySelectorAll('*').forEach(function(e){e.removeAttribute('data-agent-ref');"
                + "if(e.shadowRoot)clear(e.shadowRoot);if(e.tagName=='IFRAME'){try{if(e.contentDocument)clear(e.contentDocument);}catch(x){}}});}"
                + "clear(document);"
                + "function clean(t){return (t||'').replace(/\\s+/g,' ').trim();}"
                + "function push(l){if(!l)return;if(len>MAX){cut=true;return;}out.push(l);len+=l.length+1;}"
                + "function flush(){var t=clean(buf);buf='';if(t)push(t.length>400?t.slice(0,400)+'…':t);}"
                + "function cs(e){return (e.ownerDocument.defaultView||window).getComputedStyle(e);}"
                + "function shown(e){var s=cs(e);if(s.display=='none'||s.visibility=='hidden'||s.opacity=='0')return false;"
                + "var r=e.getBoundingClientRect();return r.width>0||r.height>0||s.display=='contents'||e.tagName=='SLOT';}"
                + "function label(e){var l=e.getAttribute('aria-label')||e.getAttribute('title')||e.getAttribute('alt');if(l)return clean(l);"
                + "if(e.id){try{var lb=e.getRootNode().querySelector('label[for=\"'+CSS.escape(e.id)+'\"]');if(lb)return clean(lb.innerText);}catch(x){}}"
                + "var pl=e.closest('label');if(pl&&pl!==e)return clean(pl.innerText);"
                + "return clean(e.getAttribute('placeholder')||e.getAttribute('name')||'');}"
                + "function inter(e){var t=e.tagName;"
                + "if(t=='A')return e.hasAttribute('href');if(t=='INPUT')return e.type!='hidden';"
                + "if(/^(BUTTON|TEXTAREA|SELECT|SUMMARY)$/.test(t))return true;"
                + "var r=e.getAttribute('role');if(r&&/^(button|link|checkbox|radio|tab|menuitem|switch|option|combobox|textbox|slider|searchbox)$/.test(r))return true;"
                + "if(e.isContentEditable&&!(e.parentElement&&e.parentElement.isContentEditable))return true;"
                + "return e.hasAttribute('onclick')||e.tabIndex>=0&&e.hasAttribute('tabindex');}"
                + "function q(s){return '\"'+s.slice(0,80)+'\"';}"
                + "function desc(e){var t=e.tagName.toLowerCase(),r=e.getAttribute('role'),s;"
                + "if(t=='a')s='link '+q(clean(e.innerText)||label(e));"
                + "else if(t=='input'){var ty=e.type||'text';"
                + "if(ty=='checkbox'||ty=='radio')s=ty+' '+q(label(e))+(e.checked?' checked':'');"
                + "else if(/^(submit|button|reset|image)$/.test(ty))s='button '+q(clean(e.value)||label(e));"
                + "else if(ty=='file')s='file input '+q(label(e))+(e.files&&e.files.length?' files: '+Array.prototype.map.call(e.files,function(f){return f.name;}).join(', '):'')"
                + "+(e.accept?' accepts '+e.accept:'')+(e.multiple?' multiple':'');"
                + "else s='input['+ty+'] '+q(label(e))+(e.value&&ty!='password'?' value='+q(e.value):'');}"
                + "else if(t=='textarea')s='textarea '+q(label(e))+(e.value?' value='+q(clean(e.value)):'');"
                + "else if(t=='select'){var o=e.options[e.selectedIndex];s='select '+q(label(e))+' selected='+q(o?clean(o.text):'')"
                + "+' options: '+Array.prototype.slice.call(e.options,0,15).map(function(o){return clean(o.text);}).join(' | ');}"
                + "else if(e.isContentEditable&&!r)s='editable '+q(clean(e.innerText)||label(e));"
                + "else s=(r||t)+' '+q(clean(e.innerText)||label(e));"
                + "if(e.disabled||e.getAttribute('aria-disabled')=='true')s+=' disabled';"
                + "if(e.getAttribute('aria-checked')=='true'||e.getAttribute('aria-selected')=='true')s+=' selected';"
                + "if(e.getAttribute('aria-expanded'))s+=' expanded='+e.getAttribute('aria-expanded');"
                + "if(t=='a'){var h=e.getAttribute('href');if(h&&h.indexOf('javascript:')!=0&&h!='#')s+=' -> '+h.slice(0,120);}"
                + "return s;}"
                // Children as rendered: a shadow root replaces the light children, a slot shows what is assigned to it.
                + "function kids(node){if(node.shadowRoot)return node.shadowRoot.childNodes;"
                + "if(node.tagName=='SLOT'){var a=node.assignedNodes({flatten:true});return a.length?a:node.childNodes;}return node.childNodes;}"
                + "function walk(node){var list=kids(node);for(var i=0;i<list.length;i++){var c=list[i];if(len>MAX){cut=true;return;}"
                + "if(c.nodeType==3){buf+=' '+c.textContent;continue;}if(c.nodeType!=1)continue;"
                + "var tag=c.tagName;if(/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|HEAD|META|LINK|svg|SVG)$/.test(tag))continue;"
                + "if(!shown(c))continue;var d=cs(c).display,block=d.indexOf('inline')!=0&&d!='contents';"
                + "if(inter(c)){flush();n++;c.setAttribute('data-agent-ref',n);push('['+n+'] '+desc(c));continue;}"
                + "if(/^H[1-6]$/.test(tag)){flush();push('#'.repeat(+tag[1])+' '+clean(c.innerText));continue;}"
                + "if(tag=='IMG'){var a=clean(c.alt);if(a){flush();push('image '+q(a));}continue;}"
                + "if(tag=='CANVAS'){flush();var r=c.getBoundingClientRect();if(r.width>40&&r.height>40)push('canvas '+Math.round(r.width)+'×'+Math.round(r.height)+' (drawn content: use a screenshot)');continue;}"
                + "if(tag=='IFRAME'||tag=='FRAME'){flush();var doc=null;try{doc=c.contentDocument;}catch(x){}"
                + "if(doc&&doc.body){push('iframe '+(c.src||'(inline)')+' {');walk(doc.body);flush();push('}');}"
                + "else push('iframe from another site, not readable (use a screenshot, or open it): '+(c.src||''));continue;}"
                + "if(tag=='BR'){flush();continue;}"
                + "if(block)flush();if(tag=='LI')buf+='- ';walk(c);if(block)flush();}}"
                + "walk(document.body||document.documentElement);flush();"
                + "var se=document.scrollingElement||document.documentElement,act=A();"
                + "return {title:document.title,url:location.href,w:innerWidth,h:innerHeight,"
                + "y:Math.round(se.scrollTop),total:Math.round(se.scrollHeight),"
                + "focus:act&&act.getAttribute&&act.getAttribute('data-agent-ref'),"
                + "text:out.join('\\n'),cut:cut,refs:n};})()";
    }

    /**
     * Scrolls element {@code ref} into view; returns its centre in CSS pixels of the top page,
     * the page width, and whether something else is on top of it.
     */
    static String locate(int ref) {
        return "(function(){" + HELPERS + "var f=F(" + ref + ");if(!f)return null;var e=f.e;"
                + "e.scrollIntoView({block:'center',inline:'center'});var r=e.getBoundingClientRect();"
                + "var x=f.ox+r.left+r.width/2,y=f.oy+r.top+r.height/2,covered=false;"
                + "if(f.ox==0&&f.oy==0&&e.ownerDocument===document){var t=document.elementFromPoint(x,y);"
                + "while(t&&t.shadowRoot){var u=t.shadowRoot.elementFromPoint(x,y);if(!u||u===t)break;t=u;}"
                + "covered=!!t&&!W(e,t)&&!W(t,e);}"
                + "return {x:x,y:y,w:innerWidth,covered:covered};})()";
    }

    static String clickRef(int ref) {
        return "(function(){" + HELPERS + "var f=F(" + ref + ");if(!f)return false;var e=f.e;"
                + "if(e.focus)e.focus();e.click();return true;})()";
    }

    static String clickPoint(float x, float y) {
        return "(function(){var e=document.elementFromPoint(" + x + "," + y + ");"
                + "while(e&&e.shadowRoot){var u=e.shadowRoot.elementFromPoint(" + x + "," + y + ");if(!u||u===e)break;e=u;}"
                + "if(!e)return false;if(e.focus)e.focus();e.click();return true;})()";
    }

    static String innerWidth() {
        return "innerWidth";
    }

    /** Whether element {@code ref} is a file input. */
    static String isFileInput(int ref) {
        return "(function(){" + HELPERS + "var f=F(" + ref + ");return !!f&&f.e.tagName=='INPUT'&&f.e.type=='file';})()";
    }

    /**
     * Puts files into file input {@code ref} directly (for when the page cannot open a file
     * chooser, as off screen): {@code files} is a JSON array of {name, type, b64}.
     */
    static String setFiles(int ref, String files) {
        return "(function(list){" + HELPERS + "var f=F(" + ref + ");if(!f)return 'Error: no element [" + ref + "]';var e=f.e;"
                + "var dt=new DataTransfer();list.forEach(function(x){var bin=atob(x.b64),a=new Uint8Array(bin.length);"
                + "for(var i=0;i<bin.length;i++)a[i]=bin.charCodeAt(i);dt.items.add(new File([a],x.name,{type:x.type}));});"
                + "if(!e.multiple&&list.length>1)return 'Error: this input takes one file';e.files=dt.files;"
                + "e.dispatchEvent(new Event('input',{bubbles:true,composed:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})("
                + files + ")";
    }

    /** The names of the files chosen in file input {@code ref}. */
    static String fileNames(int ref) {
        return "(function(){" + HELPERS + "var f=F(" + ref + ");if(!f||!f.e.files)return '';"
                + "return Array.prototype.map.call(f.e.files,function(x){return x.name+' ('+x.size+' bytes)';}).join(', ');})()";
    }

    /**
     * Types into element {@code ref} (or the focused one when ref is 0) the way a framework sees
     * it: the native value setter, then input and change events. A select picks the option whose
     * text or value matches.
     */
    static String type(int ref, String text, boolean clear) {
        return "(function(ref,text,clear){" + HELPERS + "var f=ref>0?F(ref):null,e=ref>0?(f&&f.e):A();"
                + "if(!e||e===document.body)return 'Error: no element '+(ref>0?'['+ref+'] (take a new snapshot)':'has focus');"
                + "e.scrollIntoView({block:'center'});if(e.focus)e.focus();"
                + "if(e.tagName=='SELECT'){var want=text.trim().toLowerCase();for(var i=0;i<e.options.length;i++){var o=e.options[i];"
                + "if(o.text.trim().toLowerCase()==want||o.value.toLowerCase()==want){e.selectedIndex=i;"
                + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';}}"
                + "return 'Error: no option '+JSON.stringify(text);}"
                + "if(e.tagName=='INPUT'&&e.type=='file')return 'Error: ['+ref+'] is a file input: use the upload action';"
                + "if(e.isContentEditable){var d=e.ownerDocument;if(clear)d.execCommand('selectAll',false,null);d.execCommand('insertText',false,text);return 'ok';}"
                + "if(!('value' in e))return 'Error: ['+ref+'] is not a text field';"
                // The value setter of the element's own class (React and others watch it), found up the prototype chain.
                + "var p=Object.getPrototypeOf(e),desc=null;while(p&&!(desc=Object.getOwnPropertyDescriptor(p,'value')))p=Object.getPrototypeOf(p);"
                + "var v=(clear?'':e.value)+text;if(desc&&desc.set)desc.set.call(e,v);else e.value=v;"
                + "e.dispatchEvent(new Event('input',{bubbles:true,composed:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})("
                + ref + "," + quote(text) + "," + clear + ")";
    }

    /** Enter on the focused element: key events, then the form's submit unless a handler prevented it. */
    static String submit() {
        return "(function(){" + HELPERS + "var e=A()||document.body;"
                + "var o={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true,composed:true};"
                + "var ok=e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keypress',o));"
                + "e.dispatchEvent(new KeyboardEvent('keyup',o));"
                + "if(ok&&e.form&&e.tagName!='TEXTAREA'){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();return 'submitted';}"
                + "return 'enter';})()";
    }

    /** A key as page events only, for when the WebView is off screen. */
    static String syntheticKey(String key) {
        return "(function(k){" + HELPERS + "var e=A()||document.body;var o={key:k,code:k,bubbles:true,cancelable:true,composed:true};"
                + "e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keyup',o));return 'ok';})("
                + quote(key) + ")";
    }

    /**
     * Scrolls the page, or the scrollable box under the middle of the screen when the page itself
     * does not scroll (common in apps).
     */
    static String scroll(String direction, int ref) {
        if (ref > 0) {
            return "(function(){" + HELPERS + "var f=F(" + ref + ");if(!f)return 'Error: no element [" + ref + "]';"
                    + "f.e.scrollIntoView({block:'center'});return 'ok';})()";
        }
        return "(function(dir){var el=document.elementFromPoint(innerWidth/2,innerHeight/2);"
                + "while(el&&el!==document.body&&el!==document.documentElement){var s=getComputedStyle(el);"
                + "if(el.scrollHeight>el.clientHeight+4&&/(auto|scroll)/.test(s.overflowY))break;el=el.parentElement||(el.getRootNode()&&el.getRootNode().host);}"
                + "if(!el||el===document.body||el===document.documentElement)el=document.scrollingElement||document.documentElement;"
                + "var page=el===(document.scrollingElement||document.documentElement),h=page?innerHeight:el.clientHeight;"
                + "var before=el.scrollTop;"
                + "if(dir=='top')el.scrollTop=0;else if(dir=='bottom')el.scrollTop=el.scrollHeight;"
                + "else el.scrollTop+= (dir=='up'?-1:1)*Math.round(h*0.8);"
                + "return el.scrollTop==before?'Already at the '+(dir=='up'||dir=='top'?'top':'bottom')+'.':'ok';})(" + quote(direction) + ")";
    }

    /**
     * Runs the agent's script. A Promise result is awaited by polling window.__agentEval.
     * Returns {v: value} or {e: error}, or "__pending__".
     */
    static String eval(String script) {
        return "(function(){try{var r=(0,eval)(" + quote(script) + ");"
                + "if(r&&typeof r.then=='function'){window.__agentEval='pending';"
                + "r.then(function(v){try{window.__agentEval=JSON.stringify({v:v===undefined?null:v});}catch(x){window.__agentEval=JSON.stringify({v:String(v)});}},"
                + "function(x){window.__agentEval=JSON.stringify({e:String(x&&x.stack||x)});});return '__pending__';}"
                + "try{return JSON.stringify({v:r===undefined?null:r});}catch(x){return JSON.stringify({v:String(r)});}"
                + "}catch(x){return JSON.stringify({e:String(x&&x.stack||x)});}})()";
    }

    static String evalPoll() {
        return "(function(){var v=window.__agentEval;if(v=='pending')return '__pending__';delete window.__agentEval;return v;})()";
    }

    static String containsText(String text) {
        return "(document.body&&document.body.innerText.indexOf(" + quote(text) + ")>=0)";
    }

    /** Fetches a blob: URL in the page and hands it to the app as a data: URL. */
    static String saveBlob(String url, String token, String guess) {
        // The link's download attribute names the file; Android only offers a guess.
        String name = "(function(){var a=document.querySelector('a[download][href=\"'+CSS.escape(" + quote(url) + ")+'\"]');"
                + "return a&&a.getAttribute('download')||" + quote(guess) + ";})()";
        return "(function(){var name=" + name + ";fetch(" + quote(url) + ").then(function(r){return r.blob();}).then(function(b){"
                + "var fr=new FileReader();fr.onload=function(){AgentBrowserBridge.saveDataUrl(" + quote(token) + ",name,fr.result);};"
                + "fr.onerror=function(){AgentBrowserBridge.saveDataUrl(" + quote(token) + ",name,'');};fr.readAsDataURL(b);})"
                + ".catch(function(){AgentBrowserBridge.saveDataUrl(" + quote(token) + ",name,'');});return true;})()";
    }

    /**
     * Runs before the page's own scripts: console calls are formatted here so objects arrive
     * as JSON (not "[object Object]") with the caller's file and line. The leading U+2063 tells
     * the app the location is already in the text.
     */
    static final String CONSOLE_HOOK = "(function(){if(window.__agentConsole)return;window.__agentConsole=1;"
            + "function fmt(v){try{if(v instanceof Error)return v.stack||String(v);"
            + "if(typeof v==='object'&&v!==null){if(typeof Node!=='undefined'&&v instanceof Node)"
            + "return '<'+(v.nodeName||'node').toLowerCase()+(v.id?'#'+v.id:'')+(v.className&&typeof v.className=='string'?'.'+v.className.trim().split(/\\s+/).join('.'):'')+'>';"
            + "var seen=new WeakSet();var s=JSON.stringify(v,function(k,x){if(typeof x==='object'&&x!==null){if(seen.has(x))return '[Circular]';seen.add(x);}"
            + "if(typeof x==='function')return '[Function '+(x.name||'')+']';if(typeof x==='bigint')return x+'n';if(x===undefined)return '[undefined]';return x;});"
            + "if(s===undefined)s=String(v);return s.length>2000?s.slice(0,2000)+'…':s;}"
            + "if(typeof v==='function')return '[Function '+(v.name||'')+']';if(typeof v==='symbol'||typeof v==='bigint')return v.toString();"
            + "if(v===undefined)return 'undefined';return String(v);}catch(x){return String(v);}}"
            + "['log','info','warn','error','debug'].forEach(function(m){var o=console[m];if(!o)return;"
            + "console[m]=function(){var loc='';try{var st=(new Error().stack||'').split('\\n')[2]||'';"
            + "var mm=st.match(/([^\\/\\s()]+):(\\d+):\\d+\\)?\\s*$/);if(mm)loc=' ('+mm[1]+':'+mm[2]+')';}catch(x){}"
            + "var parts=[];for(var i=0;i<arguments.length;i++)parts.push(fmt(arguments[i]));"
            + "return o.call(console,'\\u2063'+parts.join(' ')+loc);};});})();";
}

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
     * The page as text in reading order: headings as "#", text, and every element that can be
     * used as a numbered line ("[3] button "Save"") whose number the other actions take. Numbers
     * are stored on the elements (data-agent-ref) until the next snapshot.
     */
    static String snapshot(int maxChars) {
        return "(function(){var MAX=" + maxChars + ",out=[],n=0,len=0,buf='',cut=false;"
                + "document.querySelectorAll('[data-agent-ref]').forEach(function(e){e.removeAttribute('data-agent-ref');});"
                + "function clean(t){return (t||'').replace(/\\s+/g,' ').trim();}"
                + "function push(l){if(!l)return;if(len>MAX){cut=true;return;}out.push(l);len+=l.length+1;}"
                + "function flush(){var t=clean(buf);buf='';if(t)push(t.length>400?t.slice(0,400)+'…':t);}"
                + "function shown(e){var s=getComputedStyle(e);if(s.display=='none'||s.visibility=='hidden'||s.opacity=='0')return false;"
                + "var r=e.getBoundingClientRect();return r.width>0||r.height>0||s.display=='contents';}"
                + "function label(e){var l=e.getAttribute('aria-label')||e.getAttribute('title')||e.getAttribute('alt');if(l)return clean(l);"
                + "if(e.id){try{var lb=document.querySelector('label[for=\"'+CSS.escape(e.id)+'\"]');if(lb)return clean(lb.innerText);}catch(x){}}"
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
                + "function walk(node){for(var c=node.firstChild;c;c=c.nextSibling){if(len>MAX){cut=true;return;}"
                + "if(c.nodeType==3){buf+=' '+c.textContent;continue;}if(c.nodeType!=1)continue;"
                + "var tag=c.tagName;if(/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|HEAD|META|LINK|svg|SVG)$/.test(tag))continue;"
                + "if(!shown(c))continue;var d=getComputedStyle(c).display,block=d.indexOf('inline')!=0&&d!='contents';"
                + "if(inter(c)){flush();n++;c.setAttribute('data-agent-ref',n);push('['+n+'] '+desc(c));continue;}"
                + "if(/^H[1-6]$/.test(tag)){flush();push('#'.repeat(+tag[1])+' '+clean(c.innerText));continue;}"
                + "if(tag=='IMG'){var a=clean(c.alt);if(a){flush();push('image '+q(a));}continue;}"
                + "if(tag=='IFRAME'){flush();push('iframe '+(c.src||''));continue;}"
                + "if(tag=='BR'){flush();continue;}"
                + "if(block)flush();if(tag=='LI')buf+='- ';walk(c);if(block)flush();}}"
                + "walk(document.body||document.documentElement);flush();"
                + "var se=document.scrollingElement||document.documentElement;"
                + "return {title:document.title,url:location.href,w:innerWidth,h:innerHeight,"
                + "y:Math.round(se.scrollTop),total:Math.round(se.scrollHeight),"
                + "focus:document.activeElement&&document.activeElement.getAttribute('data-agent-ref'),"
                + "text:out.join('\\n'),cut:cut,refs:n};})()";
    }

    /** Scrolls element {@code ref} into view; returns its centre in CSS pixels and the width. */
    static String locate(int ref) {
        return "(function(){var e=document.querySelector('[data-agent-ref=\"" + ref + "\"]');if(!e)return null;"
                + "e.scrollIntoView({block:'center',inline:'center'});var r=e.getBoundingClientRect();"
                + "var x=r.left+r.width/2,y=r.top+r.height/2,top=document.elementFromPoint(x,y);"
                + "return {x:x,y:y,w:innerWidth,covered:!!top&&top!==e&&!e.contains(top)&&!top.contains(e)};})()";
    }

    static String clickRef(int ref) {
        return "(function(){var e=document.querySelector('[data-agent-ref=\"" + ref + "\"]');if(!e)return false;"
                + "if(e.focus)e.focus();e.click();return true;})()";
    }

    static String clickPoint(float x, float y) {
        return "(function(){var e=document.elementFromPoint(" + x + "," + y + ");if(!e)return false;"
                + "if(e.focus)e.focus();e.click();return true;})()";
    }

    static String innerWidth() {
        return "innerWidth";
    }

    /**
     * Types into element {@code ref} (or the focused one when ref is 0) the way a framework sees
     * it: the native value setter, then input and change events. A select picks the option whose
     * text or value matches.
     */
    static String type(int ref, String text, boolean clear) {
        return "(function(ref,text,clear){var e=ref>0?document.querySelector('[data-agent-ref=\"'+ref+'\"]'):document.activeElement;"
                + "if(!e||e===document.body)return 'Error: no element '+(ref>0?'['+ref+'] (take a new snapshot)':'has focus');"
                + "e.scrollIntoView({block:'center'});if(e.focus)e.focus();"
                + "if(e.tagName=='SELECT'){var want=text.trim().toLowerCase();for(var i=0;i<e.options.length;i++){var o=e.options[i];"
                + "if(o.text.trim().toLowerCase()==want||o.value.toLowerCase()==want){e.selectedIndex=i;"
                + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';}}"
                + "return 'Error: no option '+JSON.stringify(text);}"
                + "if(e.isContentEditable){if(clear)document.execCommand('selectAll',false,null);document.execCommand('insertText',false,text);return 'ok';}"
                + "if(!('value' in e))return 'Error: ['+ref+'] is not a text field';"
                + "var proto=e.tagName=='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + "var set=Object.getOwnPropertyDescriptor(proto,'value').set;set.call(e,(clear?'':e.value)+text);"
                + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})("
                + ref + "," + quote(text) + "," + clear + ")";
    }

    /** Enter on the focused element: key events, then the form's submit unless a handler prevented it. */
    static String submit() {
        return "(function(){var e=document.activeElement||document.body;"
                + "var o={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true};"
                + "var ok=e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keypress',o));"
                + "e.dispatchEvent(new KeyboardEvent('keyup',o));"
                + "if(ok&&e.form&&e.tagName!='TEXTAREA'){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();return 'submitted';}"
                + "return 'enter';})()";
    }

    /** A key as page events only, for when the WebView is off screen. */
    static String syntheticKey(String key) {
        return "(function(k){var e=document.activeElement||document.body;var o={key:k,code:k,bubbles:true,cancelable:true};"
                + "e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keyup',o));return 'ok';})("
                + quote(key) + ")";
    }

    /**
     * Scrolls the page, or the scrollable box under the middle of the screen when the page itself
     * does not scroll (common in apps).
     */
    static String scroll(String direction, int ref) {
        if (ref > 0) {
            return "(function(){var e=document.querySelector('[data-agent-ref=\"" + ref + "\"]');if(!e)return 'Error: no element [" + ref + "]';"
                    + "e.scrollIntoView({block:'center'});return 'ok';})()";
        }
        return "(function(dir){var el=document.elementFromPoint(innerWidth/2,innerHeight/2);"
                + "while(el&&el!==document.body&&el!==document.documentElement){var s=getComputedStyle(el);"
                + "if(el.scrollHeight>el.clientHeight+4&&/(auto|scroll)/.test(s.overflowY))break;el=el.parentElement;}"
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
}

package com.crest

import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Locale

/**
 * Bounded, card-focused DOM sample for import diagnostics. It intentionally contains
 * only a short outerHTML fragment of the candidate card container; scripts, styles,
 * forms and inputs are removed before the fragment is produced, and cookies, tokens,
 * authorization values, and storage are never read.
 */
data class CrestDomCandidateSample(
    val href: String = "",
    val dataTitle: String = "",
    val titleAttr: String = "",
    val imageSrc: String = "",
    val imageCurrentSrc: String = "",
    val imageAlt: String = "",
    val imageParentClass: String = "",
    val parentChain: String = "",
    val cardAncestorClasses: String = "",
    val outerHtmlFragment: String = ""
)

/**
 * Structured result of the diagnostic DOM probe run when Import Current Page is pressed.
 * Used to explain rejected imports and to identify the real rendered card markup.
 */
data class CrestDomDiagnostics(
    val url: String,
    val title: String,
    val readyState: String,
    val bodyTextLength: Int,
    val dataTitleAnchors: Int,
    val anchors: Int,
    val anchorsWithImages: Int,
    val images: Int = 0,
    val imagesWithNaturalWidth: Int = 0,
    val imagesWithCurrentSrc: Int = 0,
    val videoElements: Int = 0,
    val latestVideosElements: Int = 0,
    val hasDetailTitle: Boolean = false,
    val videoCardClassElements: Int = 0,
    val detailLikeAnchors: Int = 0,
    val thumbnailLinks: Int = 0,
    val listingCandidates: Int = 0,
    val loopVideoCards: Int = 0,
    val candidates: List<CrestDomCandidateSample> = emptyList()
)

object CrestImportDiagnostics {
    /** Maximum candidate samples returned by the diagnostic script. */
    const val MAX_SAMPLES = 4

    /**
     * Diagnostic probe evaluated when Import Current Page is pressed. It returns counts
     * for anchors, images, videos, thumbnails, headings, detail title, and card-like
     * classes plus a few bounded candidate-card samples. It never serializes the whole
     * document, never accesses cookies/storage/credentials, and strips scripts, styles,
     * forms, and inputs from sampled fragments.
     */
    val SCRIPT: String = buildString {
        append("(function(){try{")
        append("var d=document;")
        append("var body=d.body?(d.body.innerText||d.body.textContent||''):'';")
        append("function cls(e){try{return e&&e.className&&typeof e.className==='string'?e.className.trim().slice(0,120):'';}catch(x){return '';}}")
        append("function chain(el){var out='';var p=el;var n=0;while(p&&p.nodeType===1&&n<4){var c=cls(p);if(c){out+=(out?'>':'')+String(p.tagName||'').toLowerCase()+'.'+c;}p=p.parentElement;n++;}return out.slice(0,220);}")
        append("function excluded(el){var p=el;while(p&&p.nodeType===1){var tag=String(p.tagName||'').toLowerCase();")
        append("if(tag==='nav'||tag==='header'||tag==='footer'||tag==='aside')return true;")
        append("var c=(cls(p)+' '+String(p.id||'')).toLowerCase();")
        append("if(/(^|[^a-z])(nav|menu|logo|brand|footer|header|sidebar|widget|advert|sponsor|social|share|breadcrumb|pagination|pager|consent)([^a-z]|${'$'})/.test(c))return true;")
        append("p=p.parentElement;}return false;}")
        append("function imgUrl(el){var imgs=el.querySelectorAll('img');var at=['data-lazy-src','data-src','src'];")
        append("for(var i=0;i<imgs.length&&i<8;i++){var im=imgs[i];for(var j=0;j<at.length;j++){")
        append("var s=String(im.getAttribute(at[j])||'').trim();if(!s||/^data:/i.test(s))continue;")
        append("if(/^https?:\\/\\//i.test(s)||s.charAt(0)==='/')return {url:s,img:im};}}return null;}")
        append("function hrefOf(a){var h=String(a.getAttribute('href')||'').trim();")
        append("if(!h||h==='#'||/^(javascript:|mailto:|tel:|data:|about:)/i.test(h))return '';return h;}")
        append("function detailLike(h){var u;try{u=new URL(h,location.href);}catch(e){return false;}")
        append("if(u.protocol!=='https:')return false;")
        append("var host=u.hostname.toLowerCase().replace(/^www\\./,'');if(host!=='uncutmaza.cc')return false;")
        append("var p=u.pathname||'/';if(p==='/'||p==='')return false;")
        append("if(/^\\/(category|tag|author|page|feed|search|wp-|wp-content|wp-json|login|register|account|contact|privacy|dmca|about|terms|disclaimer)(\\/|${'$'})/i.test(p))return false;")
        append("if(/\\.(jpg|jpeg|png|gif|webp|svg|css|js|zip|rar|pdf)${'$'}/i.test(p))return false;")
        append("if(/[?&]s=/.test(u.search||''))return false;")
        append("if(/\\/page\\/\\d+\\/?${'$'}/i.test(p))return false;return true;}")
        append("function titleOf(a){var t=String(a.getAttribute('data-title')||'').trim();")
        append("if(!t)t=String(a.getAttribute('title')||'').trim();")
        append("if(!t){var im=a.querySelector('img[alt]');if(im)t=String(im.getAttribute('alt')||'').trim();}")
        append("if(!t)t=String(a.innerText||a.textContent||'').replace(/\\s+/g,' ').trim();return t.slice(0,200);}")
        append("function cleanOuter(el){try{var c=el.cloneNode(true);")
        append("var rm=c.querySelectorAll('script,style,form,input,button,noscript');")
        append("for(var i=0;i<rm.length;i++){rm[i].parentNode.removeChild(rm[i]);}")
        append("var out=String(c.outerHTML||'').replace(/\\s+/g,' ').trim();return out.slice(0,240);}catch(e){return '';}}")
        append("var anchors=d.querySelectorAll('a');")
        append("var dataTitle=d.querySelectorAll('a[data-title]').length;")
        append("var loopCards=d.querySelectorAll('.videos-list article.loop-video').length;")
        append("var anchorsWithImages=0;")
        append("for(var i=0;i<anchors.length&&i<400;i++){if(anchors[i].querySelector('img'))anchorsWithImages++;}")
        append("var imgs=d.querySelectorAll('img'),nw=0,nc=0;")
        append("for(var i=0;i<imgs.length&&i<400;i++){var im=imgs[i];if(im.naturalWidth>0)nw++;")
        append("var cs=String(im.currentSrc||'');if(cs&&!/^data:/i.test(cs))nc++;}")
        append("var latest=0;")
        append("try{var hs=d.querySelectorAll('h1,h2,h3,h4,h5,h6,[class*=\"title\"],[class*=\"heading\"]');")
        append("for(var i=0;i<hs.length&&i<200;i++){if(String(hs[i].textContent||'').toLowerCase().indexOf('latest videos')>=0)latest++;}}catch(e){}")
        append("if(latest===0&&body.toLowerCase().indexOf('latest videos')>=0)latest=1;")
        append("var vc=0;")
        append("try{vc=d.querySelectorAll('[class*=\"video-card\"],[class*=\"movie-card\"],[class*=\"video-item\"],[class*=\"movie-item\"],[class*=\"video\"],[class*=\"movie\"],[class*=\"card\"]').length;}catch(e){}")
        append("var detailLinks=0,thumbLinks=0,cand=0;")
        append("for(var i=0;i<anchors.length&&i<400;i++){var a=anchors[i];if(excluded(a))continue;")
        append("var href=hrefOf(a);if(!href||!detailLike(href))continue;detailLinks++;")
        append("var im=imgUrl(a);")
        append("if(!im){var p=a.parentElement,hops=0;while(p&&hops<3){var tag=String(p.tagName||'').toLowerCase();")
        append("if(tag==='body'||tag==='main')break;var pp=p.querySelectorAll('img');")
        append("if(pp.length>0&&pp.length<=2){im=imgUrl(p);if(im)break;}p=p.parentElement;hops++;}}")
        append("if(!im)continue;thumbLinks++;var t=titleOf(a);if(t.length>=2)cand++;}")
        append("var allImgs=[];for(var i=0;i<imgs.length&&i<400;i++){var im=imgs[i];if(im.naturalWidth>0)allImgs.push(im);}")
        append("allImgs.sort(function(x,y){return (y.naturalWidth*y.naturalHeight)-(x.naturalWidth*x.naturalHeight);});")
        append("var samples=[];var used={};")
        append("for(var i=0;i<allImgs.length&&i<12&&samples.length<$MAX_SAMPLES;i++){var im=allImgs[i];")
        append("var a=im.closest?im.closest('a[href]'):null;")
        append("if(!a){var p=im.parentElement;var hops=0;while(p&&!a&&hops<4){a=p.querySelector('a[href]');p=p.parentElement;hops++;}}")
        append("if(!a)continue;var href=hrefOf(a)||String(a.getAttribute('href')||'').trim();")
        append("if(!href||used[href])continue;used[href]=1;")
        append("var sc=a.closest?(a.closest('article,li,[class*=\"card\"],[class*=\"video\"],[class*=\"movie\"],[class*=\"post\"],[class*=\"item\"]')||a.parentElement||a):(a.parentElement||a);")
        append("var src='';try{src=String(im.getAttribute('src')||'').slice(0,200);}catch(e){}")
        append("samples.push({href:href.slice(0,240),")
        append("dataTitle:String(a.getAttribute('data-title')||'').slice(0,160),")
        append("titleAttr:String(a.getAttribute('title')||'').slice(0,160),")
        append("imageSrc:src,")
        append("imageCurrentSrc:String(im.currentSrc||'').slice(0,240),")
        append("imageAlt:String(im.getAttribute('alt')||'').slice(0,120),")
        append("imageParentClass:cls(im.parentElement),")
        append("parentChain:chain(im.parentElement),")
        append("cardAncestorClasses:chain(a),")
        append("outerHtmlFragment:cleanOuter(sc)});}")
        append("return {url:String(location.href||''),title:String(d.title||'').slice(0,160),")
        append("readyState:String(d.readyState||''),bodyTextLength:body.length,")
        append("dataTitleAnchors:dataTitle,anchors:anchors.length,")
        append("anchorsWithImages:anchorsWithImages,images:imgs.length,")
        append("imagesWithNaturalWidth:nw,imagesWithCurrentSrc:nc,")
        append("videoElements:d.querySelectorAll('video').length,")
        append("latestVideosElements:latest,hasDetailTitle:!!d.querySelector('h1.entry-title'),")
        append("videoCardClassElements:vc,detailLikeAnchors:detailLinks,")
        append("thumbnailLinks:thumbLinks,listingCandidates:cand,loopVideoCards:loopCards,candidates:samples};")
        append("}catch(e){return null;}})()")
    }

    private val mapper = ObjectMapper()

    /**
     * Decodes the diagnostic object exactly once. Returns null for `null`, JSON string
     * literals, non-objects, or malformed output. All string fields and sample counts are
     * bounded before use.
     */
    fun decode(raw: String?): CrestDomDiagnostics? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            val node = mapper.readTree(trimmed)
            if (node == null || !node.isObject) return null

            fun text(name: String, max: Int): String {
                val value = node.get(name)
                return if (value != null && value.isTextual) value.asText().take(max) else ""
            }

            fun number(name: String): Int {
                val value = node.get(name)
                return if (value != null && value.isNumber) value.asInt().coerceAtLeast(0) else 0
            }

            fun flag(name: String): Boolean {
                val value = node.get(name)
                return value != null && value.isBoolean && value.asBoolean()
            }

            val samplesNode = node.get("candidates")
            val samples = mutableListOf<CrestDomCandidateSample>()
            if (samplesNode != null && samplesNode.isArray) {
                for (index in 0 until minOf(samplesNode.size(), MAX_SAMPLES)) {
                    val sample = samplesNode.get(index)
                    if (sample == null || !sample.isObject) continue
                    fun sampleText(name: String, max: Int): String {
                        val value = sample.get(name)
                        return if (value != null && value.isTextual) value.asText().take(max) else ""
                    }
                    samples.add(
                        CrestDomCandidateSample(
                            href = sampleText("href", 240),
                            dataTitle = sampleText("dataTitle", 160),
                            titleAttr = sampleText("titleAttr", 160),
                            imageSrc = sampleText("imageSrc", 200),
                            imageCurrentSrc = sampleText("imageCurrentSrc", 240),
                            imageAlt = sampleText("imageAlt", 120),
                            imageParentClass = sampleText("imageParentClass", 120),
                            parentChain = sampleText("parentChain", 220),
                            cardAncestorClasses = sampleText("cardAncestorClasses", 220),
                            outerHtmlFragment = sampleText("outerHtmlFragment", 240)
                        )
                    )
                }
            }

            CrestDomDiagnostics(
                url = text("url", 300),
                title = text("title", 160),
                readyState = text("readyState", 40),
                bodyTextLength = number("bodyTextLength"),
                dataTitleAnchors = number("dataTitleAnchors"),
                anchors = number("anchors"),
                anchorsWithImages = number("anchorsWithImages"),
                images = number("images"),
                imagesWithNaturalWidth = number("imagesWithNaturalWidth"),
                imagesWithCurrentSrc = number("imagesWithCurrentSrc"),
                videoElements = number("videoElements"),
                latestVideosElements = number("latestVideosElements"),
                hasDetailTitle = flag("hasDetailTitle"),
                videoCardClassElements = number("videoCardClassElements"),
                detailLikeAnchors = number("detailLikeAnchors"),
                thumbnailLinks = number("thumbnailLinks"),
                listingCandidates = number("listingCandidates"),
                loopVideoCards = number("loopVideoCards"),
                candidates = samples
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Plain-text diagnostic report shown after a rejected manual import. It includes the
     * required candidate anchor, candidate thumbnail link, valid card counts, the actual
     * reason, probe counters, and at most three bounded candidate samples. It never
     * includes full document HTML, cookies, tokens, or storage values.
     */
    fun failureReport(
        diagnostics: CrestDomDiagnostics?,
        validCardCount: Int,
        reason: String
    ): String {
        val safeReason = reason.trim().replace(Regex("\\s+"), " ").take(500)
        val builder = StringBuilder()
        if (diagnostics == null) {
            builder.append("Candidate anchors found: n/a")
            builder.append("\nCandidate thumbnail links found: n/a")
            builder.append("\nValid card count: ").append(validCardCount.coerceAtLeast(0))
            builder.append("\nReason: ").append(safeReason)
            return builder.toString()
        }
        builder.append("Card detection diagnostics:")
        builder.append("\nURL: ").append(CrestAccessDiagnostics.redactSecrets(diagnostics.url).take(200))
        builder.append("\nTitle: ").append(diagnostics.title.take(120))
        builder.append("\nReady state: ").append(diagnostics.readyState.ifBlank { "unknown" })
        builder.append("\nCandidate anchors found: ").append(diagnostics.detailLikeAnchors)
        builder.append("\nCandidate thumbnail links found: ").append(diagnostics.thumbnailLinks)
        builder.append("\nValid card count: ").append(validCardCount.coerceAtLeast(0))
        builder.append("\nReason: ").append(safeReason)
        builder.append("\nProbe: a[data-title]=").append(diagnostics.dataTitleAnchors)
            .append(", .videos-list article.loop-video=").append(diagnostics.loopVideoCards)
            .append(", anchors=").append(diagnostics.anchors)
            .append(", anchors with images=").append(diagnostics.anchorsWithImages)
            .append(", images=").append(diagnostics.images)
            .append(", loaded images=").append(diagnostics.imagesWithNaturalWidth)
            .append(", images with currentSrc=").append(diagnostics.imagesWithCurrentSrc)
            .append(", videos=").append(diagnostics.videoElements)
            .append(", 'Latest videos' elements=").append(diagnostics.latestVideosElements)
            .append(", h1.entry-title=").append(diagnostics.hasDetailTitle)
            .append(", video-card-like elements=").append(diagnostics.videoCardClassElements)
            .append(", listing candidates=").append(diagnostics.listingCandidates)
        diagnostics.candidates.take(3).forEachIndexed { index, sample ->
            builder.append("\nCandidate ").append(index + 1)
                .append(": href=").append(CrestAccessDiagnostics.redactSecrets(sample.href).take(160))
                .append(", title=").append(sample.titleAttr.ifBlank { sample.dataTitle }.take(120))
                .append(", img=").append(sample.imageCurrentSrc.ifBlank { sample.imageSrc }.take(160))
                .append(", alt=").append(sample.imageAlt.take(80))
                .append(", imgParent=").append(sample.imageParentClass.take(100))
                .append(", parentChain=").append(sample.parentChain.take(140))
                .append(", cardAncestors=").append(sample.cardAncestorClasses.take(140))
            if (sample.outerHtmlFragment.isNotBlank()) {
                builder.append("\n  html=").append(sample.outerHtmlFragment.take(240))
            }
        }
        return builder.toString()
    }

    /** One-line summary used for tests and compact status lines. */
    fun compactSummary(diagnostics: CrestDomDiagnostics): String {
        return "anchors=${diagnostics.anchors}, anchorsWithImages=${diagnostics.anchorsWithImages}, " +
            "a[data-title]=${diagnostics.dataTitleAnchors}, " +
            "loadedImages=${diagnostics.imagesWithNaturalWidth}, " +
            "latestVideosElements=${diagnostics.latestVideosElements}, " +
            "listingCandidates=${diagnostics.listingCandidates}"
    }

    /** True when a rendered document has enough card-focused structure to inspect further. */
    fun describeCounts(diagnostics: CrestDomDiagnostics): String {
        return String.format(
            Locale.US,
            "data-title=%d, anchors=%d, anchorsWithImages=%d, images=%d, loadedImages=%d, " +
                "currentSrcImages=%d, videos=%d, latestVideos=%d, detailTitle=%s, " +
                "cardLikeClasses=%d, detailLinks=%d, thumbnailLinks=%d, listingCandidates=%d",
            diagnostics.dataTitleAnchors,
            diagnostics.anchors,
            diagnostics.anchorsWithImages,
            diagnostics.images,
            diagnostics.imagesWithNaturalWidth,
            diagnostics.imagesWithCurrentSrc,
            diagnostics.videoElements,
            diagnostics.latestVideosElements,
            diagnostics.hasDetailTitle,
            diagnostics.videoCardClassElements,
            diagnostics.detailLikeAnchors,
            diagnostics.thumbnailLinks,
            diagnostics.listingCandidates
        )
    }
}

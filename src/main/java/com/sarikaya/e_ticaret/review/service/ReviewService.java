package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.ai.ReviewSummaries;
import com.sarikaya.e_ticaret.review.dto.MyReviewStatus;
import com.sarikaya.e_ticaret.review.dto.OwnReview;
import com.sarikaya.e_ticaret.review.dto.ReviewMeResponse;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.entity.ProductReview;
import com.sarikaya.e_ticaret.review.entity.ProductReviewRevision;
import com.sarikaya.e_ticaret.review.entity.ReviewStatus;
import com.sarikaya.e_ticaret.review.filter.FilterReason;
import com.sarikaya.e_ticaret.review.filter.ReviewContentFilter;
import com.sarikaya.e_ticaret.review.repository.ProductReviewRepository;
import com.sarikaya.e_ticaret.review.repository.ProductReviewRevisionRepository;
import com.sarikaya.e_ticaret.review.repository.ReviewVoteRepository;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Arrays;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Yorum yazma, düzenleme, silme ve kullanıcının kendi yorum bilgileri.
 * <p>
 * Sayıları değiştiren her işlem kilit sırasını izler: önce ürünün sayı satırı (lockStats), sonra yorum satırı.
 * Aynı kullanıcının aynı ürüne paralel iki yorumu bu kilitle sıraya girer; ikincisi 409 alır (veritabanındaki
 * kısmi tekil index de ayrıca korur). Satırlar fiziksel olarak silinmez; düzenlemede eski sürüm
 * product_review_revisions'a yazılır.
 * <p>
 * Yorum metni ve kullanıcı adı loglanmaz.
 */
@Service
public class ReviewService {
    /** Ürün sayfasında gösterilecek en çok kendi yorum kartı (sınırsız yorumda yanıt büyümesin). */
    static final int MAX_OWN_REVIEWS = 50;
    static final String HIDDEN_MESSAGE = "Bu değerlendirme yönetici tarafından yayından kaldırıldı.";

    private final ProductReviewRepository reviews;
    private final ProductReviewRevisionRepository revisions;
    private final ReviewVoteRepository votes;
    private final ReviewStatsService stats;
    private final ReviewEligibility eligibility;
    private final ReviewContentFilter filter;
    private final ReviewProducts products;
    private final ReviewSummaries aiSummaries;

    public ReviewService(ProductReviewRepository reviews, ProductReviewRevisionRepository revisions,
                         ReviewVoteRepository votes, ReviewStatsService stats, ReviewEligibility eligibility,
                         ReviewContentFilter filter, ReviewProducts products, ReviewSummaries aiSummaries) {
        this.reviews = reviews;
        this.revisions = revisions;
        this.votes = votes;
        this.stats = stats;
        this.eligibility = eligibility;
        this.filter = filter;
        this.products = products;
        this.aiSummaries = aiSummaries;
    }

    @Transactional
    public OwnReview create(User user, long productId, ReviewInput input) {
        if (user.getRole() == Role.ADMIN) {
            throw ReviewException.forbidden("ADMIN_CANNOT_REVIEW", "Yönetici hesabıyla değerlendirme yapılamaz.");
        }
        products.requireVisible(productId, false);
        stats.lockStats(productId);
        // SINIRSIZ YORUM (sahip kararı 2026-12-11): aynı ürüne birden fazla yorum yazılabilir. Geri almak için
        // bu üç satırı aç, V43'teki index'i yeniden kur (önce fazladan yorumlar için sahibe sor).
        // if (reviews.findActive(productId, user.getId()).isPresent()) {
        //     throw alreadyExists();
        // }
        switch (eligibility.evaluate(user.getId(), user.getRole(), productId)) {
            case CAN_REVIEW -> { }
            case NOT_DELIVERED -> throw ReviewException.forbidden("REVIEW_NOT_DELIVERED",
                    "Ürün teslim edildikten sonra değerlendirme yapabilirsiniz.");
            default -> throw ReviewException.forbidden("REVIEW_NOT_ELIGIBLE",
                    "Yalnızca bu ürünü satın alıp teslim alan müşteriler değerlendirme yapabilir.");
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ProductReview review = new ProductReview();
        review.setProductId(productId);
        review.setUserId(user.getId());
        review.setCreatedAt(now);
        apply(review, user, input, now);
        try {
            reviews.saveAndFlush(review);
        } catch (DataIntegrityViolationException e) {
            // Kilit sırası bunu önler; yine de tekil index ihlali kullanıcıya 409 olarak döner.
            throw alreadyExists();
        }
        stats.recompute(productId);
        return own(review, false);
    }

    @Transactional
    public OwnReview update(User user, long reviewId, ReviewInput input) {
        ProductReview review = lockOwn(user, reviewId, true);
        if (review.getStatus() == ReviewStatus.HIDDEN) {
            throw ReviewException.conflict("REVIEW_HIDDEN_BY_ADMIN", HIDDEN_MESSAGE);
        }
        ProductReviewRevision revision = new ProductReviewRevision();
        revision.setReviewId(review.getId());
        revision.setRating(review.getRating());
        revision.setBody(review.getBody());
        revision.setDisplayName(review.getDisplayName());
        revision.setDisplayNameMode(review.getDisplayNameMode());
        revision.setStatus(review.getStatus());
        revision.setWrittenAt(review.getEditedAt() != null ? review.getEditedAt() : review.getCreatedAt());
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        revision.setReplacedAt(now);
        revisions.save(revision);

        boolean hadPublishedText = hasPublishedText(review);
        review.setRejectReasonsFrom(null); // apply kesin küfürde yeniden yazar
        apply(review, user, input, now);
        review.setEditedAt(now);
        stats.recompute(review.getProductId());
        closeSummaryIfWithdrawn(hadPublishedText, review);
        return own(review, votes.existsByIdReviewIdAndIdUserId(review.getId(), user.getId()));
    }

    /** Sahibi her durumdaki yorumunu silebilir (yumuşak silme). Silinmiş yorum 404. */
    @Transactional
    public void delete(User user, long reviewId) {
        ProductReview review = lockOwn(user, reviewId, false);
        Instant now = Instant.now();
        boolean hadPublishedText = hasPublishedText(review);
        review.setStatus(ReviewStatus.DELETED);
        review.setDeletedAt(now);
        review.setUpdatedAt(now);
        stats.recompute(review.getProductId());
        closeSummaryIfWithdrawn(hadPublishedText, review);
    }

    private static boolean hasPublishedText(ProductReview review) {
        return review.getStatus() == ReviewStatus.PUBLISHED && review.getBody() != null;
    }

    /**
     * Yayındaki metin artık yayında değilse (silindi, metin kaldırıldı, incelemeye düştü) onu içerebilecek yapay
     * zekâ özeti aynı transaction'da kapatılır. Metinle yayında kalan düzenleme özeti kapatmaz. Hiç yayınlanmamış
     * ya da metni daha önce çekilmiş yorumda kapatılacak bir şey yoktur (o an zaten kapatılmıştı).
     */
    private void closeSummaryIfWithdrawn(boolean hadPublishedText, ProductReview review) {
        if (hadPublishedText && !hasPublishedText(review)) {
            aiSummaries.suppressAfterWithdrawal(review.getProductId());
        }
    }

    @Transactional(readOnly = true)
    public ReviewMeResponse me(User user, long productId) {
        boolean admin = user.getRole() == Role.ADMIN;
        products.requireVisible(productId, admin);
        DisplayNames.Options options = DisplayNames.options(user.getFirstName(), user.getLastName());
        Map<String, String> nameOptions = new LinkedHashMap<>();
        nameOptions.put(NameDisplay.FULL.name(), options.full());
        nameOptions.put(NameDisplay.MASKED.name(), options.masked());
        nameOptions.put(NameDisplay.INITIALS.name(), options.initials());
        if (admin) {
            return new ReviewMeResponse(ReviewEligibility.Result.ADMIN.name(), null, List.of(), nameOptions);
        }
        // SINIRSIZ YORUM (sahip kararı 2026-12-11): form her zaman açık; kullanıcının yorumları
        // "reviews" listesinde döner (durumunu görür, düzenler, siler).
        // Geri almak için aşağıdaki satırları yorumdan çıkar.
        // ProductReview existing = reviews.findActive(productId, user.getId()).orElse(null);
        // if (existing != null) {
        //     return new ReviewMeResponse("ALREADY_REVIEWED",
        //             own(existing, votes.existsByIdReviewIdAndIdUserId(existing.getId(), user.getId())), nameOptions);
        // }
        return new ReviewMeResponse(eligibility.evaluate(user.getId(), user.getRole(), productId).name(), null,
                reviews.findActiveByUserAndProduct(user.getId(), productId, Limit.of(MAX_OWN_REVIEWS)).stream()
                        .map(r -> own(r, false)).toList(), // kendi yorumuna oy verilemez
                nameOptions);
    }

    @Transactional(readOnly = true)
    public List<MyReviewStatus> mine(User user) {
        return reviews.findActiveByUser(user.getId()).stream()
                .map(r -> new MyReviewStatus(r.getProductId(), r.getId(), r.getStatus().name()))
                .toList();
    }

    /**
     * Yorumu kilit sırasıyla (ürün sayıları → yorum) kilitler ve sahibini denetler. Yok ya da silinmişse 404,
     * başkasınınsa 403 REVIEW_FORBIDDEN. requireVisible ise ürün pasif ya da test ürünüyse 404; silme bunu istemez (kullanıcı
     * satıştan kalkmış üründeki kendi yorumunu da silebilir).
     */
    private ProductReview lockOwn(User user, long reviewId, boolean requireVisible) {
        // Kilitten önce yalnızca id'ler okunur (varlık oturuma yüklenmez); durum kilitten sonra taze okunur.
        ProductReviewRepository.Keys keys = reviews.findKeysById(reviewId).orElseThrow(ReviewException::reviewNotFound);
        if (!keys.getUserId().equals(user.getId())) {
            throw ReviewException.forbidden("REVIEW_FORBIDDEN", "Bu değerlendirme üzerinde işlem yapamazsınız.");
        }
        if (requireVisible) {
            products.requireVisible(keys.getProductId(), false);
        }
        stats.lockStats(keys.getProductId());
        ProductReview review = reviews.findByIdForUpdate(reviewId).orElseThrow(ReviewException::reviewNotFound);
        if (review.getStatus() == ReviewStatus.DELETED) {
            throw ReviewException.reviewNotFound();
        }
        return review;
    }

    /**
     * Puan, metin, görünen isim ve filtre sonucunu yazar. Filtreye metin ve her seçenekte görünen
     * isim girer (profildeki ad/soyad bağlantı ya da küfür taşıyabilir; harf harf yazılmış ad baş harflerde de
     * okunur; bkz. {@link DisplayNames#filterText}). Takılan bir şey yoksa yorum (metinsiz olsa da) doğrudan yayına çıkar, varsa IN_REVIEW.
     * "Kesin küfür" işaretli kelime varsa (PROFANITY_SEVERE) yorum yöneticiye sorulmadan REJECTED olur, sebep INAPPROPRIATE
     * (sahip kararı 2026-12-09). Silme yok; yazan düzeltip yeniden kaydedebilir. moderated_at/by boş kalır (sistem kararı).
     */
    private void apply(ProductReview review, User user, ReviewInput input, Instant now) {
        DisplayNames.Result name = DisplayNames.compute(user.getFirstName(), user.getLastName(), input.nameDisplay());
        Set<FilterReason> reasons = EnumSet.noneOf(FilterReason.class);
        // Yapay zekânın çektiği yorum aynı puan ve metinle yeniden kaydedilirse incelemede kalır: aynı imza yeniden
        // analiz edilmez, yoksa yorum yalnızca "kaydet"e basılarak yayına dönerdi. Metin ya da puan değişirse yeni
        // sürüm yayına girer ve yeniden analiz edilir (imza değişti).
        if (Objects.equals(review.getRating(), input.rating()) && Objects.equals(review.getBody(), input.text())) {
            reasons.addAll(aiHeld(review));
        }
        if (input.text() != null) {
            reasons.addAll(filter.check(input.text()));
        }
        // İsimde yakalanan kesin küfür otomatik ret yapmaz: baş harfleri tesadüfen kelime oluşturan gerçek isimler
        // haksız yere reddedilmesin; yönetici karar verir (IN_REVIEW, PROFANITY).
        filter.check(DisplayNames.filterText(user.getFirstName(), user.getLastName(), name)).stream()
                .map(reason -> reason == FilterReason.PROFANITY_SEVERE ? FilterReason.PROFANITY : reason)
                .forEach(reasons::add);
        review.setRating(input.rating());
        review.setBody(input.text());
        review.setDisplayName(name.text());
        review.setDisplayNameMode(name.mode());
        review.setUpdatedAt(now);
        if (reasons.isEmpty()) {
            if (review.getStatus() != ReviewStatus.PUBLISHED) {
                review.setPublishedAt(now);
            }
            review.setStatus(ReviewStatus.PUBLISHED);
            review.setFilterReasons(null);
        } else {
            review.setStatus(reasons.contains(FilterReason.PROFANITY_SEVERE) ? ReviewStatus.REJECTED : ReviewStatus.IN_REVIEW);
            if (review.getStatus() == ReviewStatus.REJECTED) {
                review.setRejectReasonsFrom(List.of(FilterReason.PROFANITY_SEVERE.rejectReason()));
                // Otomatik ret yöneticinin kararı değildir; eski karar izi ekranda yanıltmasın.
                review.setModeratedAt(null);
                review.setModeratedBy(null);
            }
            review.setFilterReasons(reasons.stream().map(Enum::name).sorted().collect(Collectors.joining(",")));
        }
    }

    /** Yapay zekânın incelemeye çektiği yorumun yapay zekâ sebepleri (kötü içerik, ürünle ilgisiz). */
    private static Set<FilterReason> aiHeld(ProductReview review) {
        Set<FilterReason> held = EnumSet.noneOf(FilterReason.class);
        String reasons = review.getFilterReasons();
        if (review.getStatus() == ReviewStatus.IN_REVIEW && reasons != null) {
            List<String> codes = Arrays.asList(reasons.split(","));
            for (FilterReason ai : List.of(FilterReason.AI_OFFENSIVE, FilterReason.AI_OFF_PRODUCT)) {
                if (codes.contains(ai.name())) {
                    held.add(ai);
                }
            }
        }
        return held;
    }

    private OwnReview own(ProductReview review, boolean votedByMe) {
        return new OwnReview(review.getId(), review.getRating(), review.getBody(), review.getDisplayName(),
                review.getCreatedAt(), review.getEditedAt() != null,
                eligibility.verifiedPurchase(review.getUserId(), review.getProductId()),
                review.getHelpfulCount(), votedByMe, true, review.getStatus().name(), statusReason(review), statusReasons(review),
                nameDisplay(review.getDisplayNameMode()));
    }

    /**
     * Reddedilen yorumun sebep kodu (LINK, CONTACT, INAPPROPRIATE, FORMAT); diğer durumlarda null. Türkçe metni
     * ön yüz koddan üretir (RejectReason.label ile aynı). Yakalanan kelime ya da admin notu hiç dönmez.
     */
    static List<String> statusReasons(ProductReview review) {
        if (review.getStatus() != ReviewStatus.REJECTED) {
            return List.of();
        }
        if (review.getRejectReasons() != null && !review.getRejectReasons().isBlank()) {
            return List.of(review.getRejectReasons().split(","));
        }
        return review.getRejectReason() == null ? List.of() : List.of(review.getRejectReason().name());
    }

    static String statusReason(ProductReview review) {
        return review.getStatus() == ReviewStatus.REJECTED && review.getRejectReason() != null
                ? review.getRejectReason().name() : null;
    }

    /**
     * Formun ön seçimi için görünen isim seçimi. Ad ve soyad boşken saklanan ANON ("Mağaza müşterisi"),
     * formda ayrı bir seçenek olmadığından varsayılan seçim olan MASKED olarak döner.
     */
    private static String nameDisplay(NameDisplay mode) {
        return mode == NameDisplay.ANON ? NameDisplay.MASKED.name() : mode.name();
    }

    private static ReviewException alreadyExists() {
        return new ReviewException(HttpStatus.CONFLICT, "REVIEW_ALREADY_EXISTS",
                "Bu ürünü zaten değerlendirdiniz. Mevcut değerlendirmenizi düzenleyebilirsiniz.");
    }
}

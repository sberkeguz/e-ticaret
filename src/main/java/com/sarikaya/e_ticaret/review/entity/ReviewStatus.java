package com.sarikaya.e_ticaret.review.entity;

/**
 * Yorumun durumu. Ortalamaya, sayılara ve listeye yalnızca PUBLISHED girer.
 * <ul>
 *   <li>PUBLISHED: yayında.</li>
 *   <li>IN_REVIEW: filtreye takıldı, admin kararı bekliyor; yalnızca yazanı görür.</li>
 *   <li>REJECTED: admin reddetti (sebep reject_reason'da); yazanı düzenleyip yeniden gönderebilir.</li>
 *   <li>HIDDEN: admin yayından kaldırdı; geri alınabilir, yazanı düzenleyemez.</li>
 *   <li>DELETED: yazanı sildi (yumuşak silme, satır kalır); aynı ürüne yeniden yorum yazılabilir.</li>
 * </ul>
 */
public enum ReviewStatus {
    PUBLISHED,
    IN_REVIEW,
    REJECTED,
    HIDDEN,
    DELETED
}

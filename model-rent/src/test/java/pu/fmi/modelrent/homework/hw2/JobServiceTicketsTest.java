package pu.fmi.modelrent.homework.hw2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pu.fmi.modelrent.exception.ModelRentException;
import pu.fmi.modelrent.external.BillingService;
import pu.fmi.modelrent.external.NotificationService;
import pu.fmi.modelrent.external.PaymentDeclinedException;
import pu.fmi.modelrent.model.Client;
import pu.fmi.modelrent.model.Job;
import pu.fmi.modelrent.model.enums.JobStatus;
import pu.fmi.modelrent.model.enums.Role;
import pu.fmi.modelrent.repository.ModelRepository;
import pu.fmi.modelrent.service.JobService;
import pu.fmi.modelrent.service.PriceCalculator;

/**
 * Домашна работа 2: Поддръжката на ModelRent.
 *
 * <p>Банката и имейл сървърът са mock. ModelRepository и PriceCalculator са истински, защото са
 * бързи и предвидими. Client е истински обект, а където се брои addUsedTokens, е spy.
 */
@ExtendWith(MockitoExtension.class)
class JobServiceTicketsTest {

  private static final String SMALL_MODEL = "maritsa-small-1";

  @Mock private NotificationService notificationService;
  @Mock private BillingService billingService;

  private JobService jobService;

  @BeforeEach
  void setUp() {
    jobService =
        new JobService(
            new ModelRepository(), new PriceCalculator(), notificationService, billingService);
  }

  /** Подава и стартира задача към maritsa-small-1 (0.10 за 1000 токена). */
  private Job startedJob(Client client, long tokens) {
    Job job = jobService.submitJob(client, SMALL_MODEL, tokens);
    return jobService.startJob(job.getId());
  }

  // ==================== Част 1. Тестът, на който никой не вярва ====================

  // 1а. При 3 пускания паднаха 3, 2 и 3 от 50 опита, всички със съобщение „Payment declined“, а
  //     един успешен опит отнема около 3,5 секунди.
  //     Бавен е, защото използва истинските услуги: BillingService чака 1,5 секунди за банката, а
  //     NotificationService още 2 секунди за имейл сървъра.
  //     Понякога пада, защото BillingService отказва на случаен принцип около 1 от 10 плащания
  //     (Random), и тогава completeJob хвърля „Payment declined“, без в нашия код да има грешка.

  // 1б. Банката и имейл сървърът са mock: няма чакане и няма случайност.
  @Test
  void completeJobChargesClientReleasesModelAndSendsMessage() {
    // Arrange
    Client ana = new Client("Ана", Role.STUDENT);
    Job job = startedJob(ana, 10_000);

    // Act
    jobService.completeJob(job.getId());

    // Assert
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);

    // 10 * 0.10 = 1.00; -50% за студент = 0.50
    assertThat(job.getPrice()).isEqualByComparingTo("0.50");
    verify(billingService, times(1)).charge(any(), any());
    verify(billingService).charge(ana, job.getPrice());
    verify(notificationService).send(ana, "Job #1 completed");
  }

  // ==================== Част 2. Пощенската кутия: основателно или не? ====================

  // Тикет #101: НЕОСНОВАТЕЛНО - задачата наистина е RUNNING и моделът е зает, но токените на Ана не са изразходвани (addUsedTokens не е извикан) и имейл не е изпратен.
  @Test
  void declinedPaymentLeavesJobRunningAndDoesNotUseTokens() {
    // Arrange
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = startedJob(ana, 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
        .when(billingService)
        .charge(ana, job.getPrice());

    // Act + Assert
    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
        .isExactlyInstanceOf(ModelRentException.class)
        .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();

    verify(ana, never()).addUsedTokens(anyLong());
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verifyNoInteractions(notificationService);
  }

  // Тикет #102: НЕОСНОВАТЕЛНО - цената наистина е 0.00, но системата изобщо не се е обърнала към банката.
  @Test
  void freeJobIsCompletedWithoutPaymentAttempt() {
    // Arrange
    Client maria = new Client("Мария", Role.PHD);
    Job job = startedJob(maria, 1);

    // 0.001 * 0.10 = 0.0001; -30% за докторант = 0.00007 -> 0.00
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");

    // Act
    jobService.completeJob(job.getId());

    // Assert: charge не е извикан с никакви аргументи
    verify(billingService, never()).charge(any(), any());
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    verify(notificationService).send(maria, "Job #1 completed");
  }

  // Тикет #103: НЕОСНОВАТЕЛНО - имейлът наистина не е тръгнал, но задачата е приключила и затова Георги правилно е таксуван с цената ѝ.
  @Test
  void jobIsCompletedAndChargedEvenWhenEmailFails() {
    // Arrange
    Client georgi = new Client("Георги", Role.PARTNER);
    Job job = startedJob(georgi, 10_000);
    doThrow(new RuntimeException("SMTP server is down"))
        .when(notificationService)
        .send(georgi, "Job #1 completed");

    // Act + Assert: грешката от имейла не стига до потребителя
    assertThatCode(() -> jobService.completeJob(job.getId())).doesNotThrowAnyException();

    // имало е опит за изпращане и точно той е паднал
    verify(notificationService).send(georgi, "Job #1 completed");

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(georgi.getUsedTokensThisMonth()).isEqualTo(10_000);

    // 10 * 0.10 = 1.00; партньорите нямат отстъпка
    verify(billingService, times(1)).charge(georgi, new BigDecimal("1.00"));
  }

  // Тикет #104: НЕОСНОВАТЕЛНО - банката е извикана два пъти, но първия път е отказала, затова парите са взети веднъж и токените са отчетени веднъж.
  @Test
  void secondAttemptAfterDeclinedPaymentChargesAndCountsTokensOnce() {
    // Arrange: първият опит е отказан, вторият минава
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = startedJob(ana, 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
        .doNothing()
        .when(billingService)
        .charge(ana, job.getPrice());

    // Act + Assert: първи опит
    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
        .isExactlyInstanceOf(ModelRentException.class)
        .hasMessage("Payment declined");

    // между двата опита нищо не е записано
    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(ana, never()).addUsedTokens(anyLong());
    verifyNoInteractions(notificationService);

    // Act: втори опит
    jobService.completeJob(job.getId());

    // Assert
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);

    // два опита за плащане: един отказан и един успешен
    verify(billingService, times(2)).charge(ana, job.getPrice());
    verify(ana, times(1)).addUsedTokens(10_000);
    verify(notificationService, times(1)).send(ana, "Job #1 completed");
  }

  // Тикет #105: ОСНОВАТЕЛНО - задачата е безплатна, но системата наистина е добавила 1 токен към изразходваните токени на Мария.
  @Test
  void freeJobStillUsesTokensFromQuota() {
    // Arrange
    Client maria = new Client("Мария", Role.PHD);
    Job job = startedJob(maria, 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");
    assertThat(maria.getUsedTokensThisMonth()).isZero();

    // Act
    jobService.completeJob(job.getId());

    // Assert
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(maria.getUsedTokensThisMonth()).isEqualTo(1);
  }
}

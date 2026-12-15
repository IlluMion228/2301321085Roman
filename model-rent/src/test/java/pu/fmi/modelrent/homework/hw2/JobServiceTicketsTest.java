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

  private Job startedJob(Client client, long tokens) {
    Job job = jobService.submitJob(client, SMALL_MODEL, tokens);
    return jobService.startJob(job.getId());
  }

  // 1а. Падат 2-3 от 50 опита с „Payment declined“, а един опит отнема около 3,5 секунди.
  //     Бавен е, защото истинските BillingService и NotificationService чакат 1,5 и 2 секунди.
  //     Понякога пада, защото BillingService отказва случайно около 1 от 10 плащания.
  @Test
  void completeJobChargesClientReleasesModelAndSendsMessage() {
    Client ana = new Client("Ана", Role.STUDENT);
    Job job = startedJob(ana, 10_000);

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);

    assertThat(job.getPrice()).isEqualByComparingTo("0.50");
    verify(billingService, times(1)).charge(any(), any());
    verify(billingService).charge(ana, job.getPrice());
    verify(notificationService).send(ana, "Job #1 completed");
  }

  // Тикет #101: НЕОСНОВАТЕЛНО - задачата наистина е RUNNING и моделът е зает, но токените на Ана не са изразходвани (addUsedTokens не е извикан) и имейл не е изпратен.
  @Test
  void declinedPaymentLeavesJobRunningAndDoesNotUseTokens() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = startedJob(ana, 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
        .when(billingService)
        .charge(ana, job.getPrice());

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
    Client maria = new Client("Мария", Role.PHD);
    Job job = startedJob(maria, 1);

    assertThat(job.getPrice()).isEqualByComparingTo("0.00");

    jobService.completeJob(job.getId());

    verify(billingService, never()).charge(any(), any());
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    verify(notificationService).send(maria, "Job #1 completed");
  }

  // Тикет #103: НЕОСНОВАТЕЛНО - имейлът наистина не е тръгнал, но задачата е приключила и затова Георги правилно е таксуван с цената ѝ.
  @Test
  void jobIsCompletedAndChargedEvenWhenEmailFails() {
    Client georgi = new Client("Георги", Role.PARTNER);
    Job job = startedJob(georgi, 10_000);
    doThrow(new RuntimeException("SMTP server is down"))
        .when(notificationService)
        .send(georgi, "Job #1 completed");

    assertThatCode(() -> jobService.completeJob(job.getId())).doesNotThrowAnyException();

    verify(notificationService).send(georgi, "Job #1 completed");

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(georgi.getUsedTokensThisMonth()).isEqualTo(10_000);

    verify(billingService, times(1)).charge(georgi, new BigDecimal("1.00"));
  }

  // Тикет #104: НЕОСНОВАТЕЛНО - банката е извикана два пъти, но първия път е отказала, затова парите са взети веднъж и токените са отчетени веднъж.
  @Test
  void secondAttemptAfterDeclinedPaymentChargesAndCountsTokensOnce() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = startedJob(ana, 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
        .doNothing()
        .when(billingService)
        .charge(ana, job.getPrice());

    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
        .isExactlyInstanceOf(ModelRentException.class)
        .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(ana, never()).addUsedTokens(anyLong());
    verifyNoInteractions(notificationService);

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);

    verify(billingService, times(2)).charge(ana, job.getPrice());
    verify(ana, times(1)).addUsedTokens(10_000);
    verify(notificationService, times(1)).send(ana, "Job #1 completed");
  }

  // Тикет #105: ОСНОВАТЕЛНО - задачата е безплатна, но системата наистина е добавила 1 токен към изразходваните токени на Мария.
  @Test
  void freeJobStillUsesTokensFromQuota() {
    Client maria = new Client("Мария", Role.PHD);
    Job job = startedJob(maria, 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");
    assertThat(maria.getUsedTokensThisMonth()).isZero();

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(maria.getUsedTokensThisMonth()).isEqualTo(1);
  }
}

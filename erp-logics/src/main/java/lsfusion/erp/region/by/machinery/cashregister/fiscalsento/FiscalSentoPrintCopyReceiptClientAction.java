package lsfusion.erp.region.by.machinery.cashregister.fiscalsento;

import lsfusion.interop.action.ClientActionDispatcher;


public class FiscalSentoPrintCopyReceiptClientAction extends FiscalSentoClientAction {

    public FiscalSentoPrintCopyReceiptClientAction(boolean isUnix, String logPath, String comPort, Integer baudRate) {
        super(isUnix, logPath, comPort, baudRate);
    }

    public Object dispatch(ClientActionDispatcher dispatcher) {

        try {
            FiscalSento.openPort(isUnix, logPath, comPort, baudRate);
            FiscalSento.repeatReceipt();
            return null;
        } catch (RuntimeException e) {
            // отмена чека тоже может упасть (касса в режиме меню, порт не открыт); исключение отсюда ушло бы на сервер
            // «Внутренней ошибкой» и потеряло исходную ошибку — возвращаем её сообщением, как в FiscalSentoPrintReceiptClientAction
            try {
                FiscalSento.cancelReceipt();
            } catch (RuntimeException cancelError) {
                return e.getMessage() + "\nНе удалось отменить чек на кассе: " + cancelError.getMessage();
            }
            return e.getMessage();
        } finally {
            FiscalSento.closePort();
        }
    }
}

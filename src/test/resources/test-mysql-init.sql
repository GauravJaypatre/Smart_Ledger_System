CREATE DATABASE IF NOT EXISTS `ledger`
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

CREATE USER IF NOT EXISTS 'ledger_migrator'@'%' IDENTIFIED BY 'ledger-migrator-test';
GRANT ALL PRIVILEGES ON `ledger`.* TO 'ledger_migrator'@'%' WITH GRANT OPTION;

CREATE USER IF NOT EXISTS 'ledger_app'@'%' IDENTIFIED BY 'ledger-app-test';
GRANT USAGE ON *.* TO 'ledger_app'@'%';

FLUSH PRIVILEGES;

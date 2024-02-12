require('dotenv').config();
const { Telegraf } = require('telegraf');
const cron = require('node-cron');
const moment = require('moment-timezone');
const fs = require('fs')

const BOT_TOKEN = '6259088255:AAEsZqdqQ3kYk4He45tg4HKruxDqCKxFjs4'; // Replace with your Telegram bot token
const CHANNEL_ID = '@nofap_test'; // Replace with your channel ID or chat ID

const bot = new Telegraf(BOT_TOKEN);

// Message for start command
bot.start((ctx) => {  
    ctx.reply(
      'سلام به ربات ما خوش اومدی', 
      { 
        parse_mode: 'HTML'
      }
    );
  });

// Function to send a message at a specific time
const sendMessage = (text, type) => {
   if (type === 'text') {
    bot.telegram.sendMessage(CHANNEL_ID, text)
    .then((message) => {
      console.log('Message sent:', message.text);
    })
    .catch((err) => {
      console.error('Error sending message:', err);
    });
  } else {
    bot.telegram.sendVideo(CHANNEL_ID,fs.readFileSync('./nofap.mp4'))
    .then((message) => {
        console.log('Message sent:', message.text);
      })
      .catch((err) => {
        console.error('Error sending message:', err);
      });
  }
};

// Schedule a job for 8:30 AM Iran time
cron.schedule('30 8 * * *', () => {
        const currentTime = moment().tz('Asia/Tehran').format('HH:mm');
    console.log(`It's ${currentTime} in Iran, sending morning message.`);
    sendMessage('Good morning!'); // Replace with your morning message
  }, {
        scheduled: true,
    timezone: "Asia/Tehran"
  });
  
// Schedule a job for 4:00 PM Iran time
cron.schedule('0 16 * * *', () => {
  const currentTime = moment().tz('Asia/Tehran').format('HH:mm');
  console.log(`It's ${currentTime} in Iran, sending afternoon message.`);
  sendMessage('Good afternoon!'); // Replace with your afternoon message
}, {
  scheduled: true,
  timezone: "Asia/Tehran"
});

bot.launch()
  .then(() => {
    sendMessage('Bot started!');
    console.log('Bot started!');
  })
  .catch((err) => {
    console.error('Bot launch error:', err);
  });